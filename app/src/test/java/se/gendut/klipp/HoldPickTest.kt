package se.gendut.klipp

import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.ClipSnap
import se.gendut.klipp.engine.FrameGrid
import se.gendut.klipp.engine.FrameHolds
import se.gendut.klipp.engine.FrameRateEffect
import se.gendut.klipp.engine.HoldPick
import se.gendut.klipp.engine.HoldPicks
import se.gendut.klipp.engine.HoldTarget
import se.gendut.klipp.engine.PausedPick
import se.gendut.klipp.engine.LayerPlanner
import se.gendut.klipp.engine.MediaInfo
import se.gendut.klipp.engine.SegSrc
import se.gendut.klipp.engine.SequenceSnap
import se.gendut.klipp.engine.Snapshot
import se.gendut.klipp.engine.TrackSnap
import kotlin.random.Random

/**
 * 521: the frame a freeze picture holds is the one playback shows at the freeze frame's first slot, as the clip moved
 * through it (review of 520: both of the old reads could take a neighbour). [HoldTarget] reads only the frame times it
 * needs; here its choice is checked against playback's rule run over every frame of the clip from its start – the
 * whole state playback has – for frame-rate offsets of 0.36 and 0.6 slot, sparse variable frame rates, other speeds,
 * another project rate, a clip's first and last frames and its end.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HoldPickTest {
    /** A file's frames (µs), its keyframes every [gop] frames. */
    private class File(val times: LongArray, val gop: Int = 15) {
        var reads = 0
        val samples = HoldTarget.Samples { from, to ->
            reads++
            // the keyframe at or before [from] (the first one when none)
            var k = 0
            for (i in times.indices step gop) if (times[i] <= from) k = i
            val out = ArrayList<Long>()
            var past = 0
            for (i in k until times.size) { out += times[i]; if (times[i] > to && ++past > 16) break }
            HoldTarget.Read(out.toLongArray(), times[k], k == 0)
        }
    }

    /**
     * Playback's frame at the slot of timeline time [tUs] for a clip that starts at [segStartUs] with in point [inRawUs]
     * (FrameSnap: on its first frame), at [speed], ending at [segEndUs]: every frame from the clip's start through the rule.
     */
    private fun truth(f: File, fps: Double, speed: Double, segStartUs: Long, inRawUs: Long, tUs: Long, segEndUs: Long, nominalUs: Long): Long? {
        val snapped = f.times.firstOrNull { it >= inRawUs - 1000 } ?: return null
        val lead = minOf(1000L, snapped)
        val clipStart = snapped - lead
        val grid = FrameGrid(fps)
        val tK = grid.timeOf(grid.slotAtOrAfter(tUs - FrameGrid.LEAD_US))
        // playback: the item's last frames are kept (FrameGrid.lastFrameAt) – one presented up to half a slot and the
        // read-ahead after its slot is that slot's frame on screen (PausedPick.Request.ownUs); the export: no item ends,
        // every frame on its slot. Both must show the same frame at the slot.
        val own = PausedPick.Request(0, 0L, false, stepUs = grid.stepUs).ownUs
        fun shown(itemEnds: Boolean, upToUs: Long): Long? {
            val rule = FrameRateEffect.Streams(fps, if (segEndUs == Long.MAX_VALUE || !itemEnds) LongArray(0) else longArrayOf(segEndUs - segStartUs), segStartUs,
                longArrayOf(nominalUs, 0L), itemEnds = itemEnds)
            var best: Long? = null
            var first: Long? = null
            for (s in f.times) {
                if (s < clipStart) continue
                if (first == null) first = s
                val tau = segStartUs + Math.round((s - clipStart) / speed)
                if (segEndUs != Long.MAX_VALUE && tau >= segEndUs) break
                val out = rule.next(tau - segStartUs) ?: continue
                if (out + segStartUs <= upToUs) best = s
            }
            return best ?: first
        }
        val playback = shown(true, tK + own)
        val export = shown(false, tK)
        assertEquals("playback and the export at $tUs µs", export, playback)
        return playback
    }

    /** The pick HoldPicks gives a freeze frame at [tUs] cut from a clip [segStartUs]…[segEndUs] (what the engine's insert leaves). */
    private fun pick(fps: Double, speed: Double, segStartUs: Long, tUs: Long, segEndUs: Long): HoldPick.Shown {
        val holdLen = 2.0
        val t = tUs / 1e6
        val clips = ArrayList<ClipSnap>()
        if (tUs > segStartUs) clips += ClipSnap(1, 7, "a", segStartUs / 1e6, t - segStartUs / 1e6, 0.0, speed, null)
        val hold = ClipSnap(2, 7, "a", t, holdLen, 5.0, speed, null, hold = 5.0)
        clips += hold
        if (segEndUs != Long.MAX_VALUE) clips += ClipSnap(3, 7, "a", t + holdLen, (segEndUs - tUs) / 1e6, 5.0, speed, null)
        return HoldPicks.forClip(fps, clips, hold) as HoldPick.Shown
    }

    /** Checks the windowed choice against [truth] at many freeze frame times. */
    private fun check(what: String, f: File, fps: Double, speed: Double, segStartUs: Long, inRawUs: Long, times: List<Long>, segEndUs: Long = Long.MAX_VALUE,
                      nominalUs: Long = 0L): Int {
        var n = 0
        val clipEnd = segEndUs
        for (tUs in times) {
            if (tUs < segStartUs || (clipEnd != Long.MAX_VALUE && tUs >= clipEnd)) continue
            val p = pick(fps, speed, segStartUs, tUs, segEndUs)
            val secUs = inRawUs + Math.round((tUs - segStartUs) * speed)
            val inRaw = secUs - Math.round(p.backUs * p.speed)
            assertTrue("$what: the clip's in point from the freeze frame's time", kotlin.math.abs(inRaw - inRawUs) <= 1)
            val snapped = f.times.first { it >= inRaw - 1000 }
            val want = truth(f, fps, speed, segStartUs, inRawUs, tUs, segEndUs, nominalUs)
            val got = HoldTarget.find(p, secUs, snapped, nominalUs, f.samples).us
            assertEquals("$what at t=$tUs µs (pick ${p.tag})", want, got)
            n++
        }
        return n
    }

    private fun cfr(fps: Double, seconds: Double, offsetUs: Long = 0L) = File(LongArray((seconds * fps).toInt()) { i -> Math.round(i * 1e6 / fps) + offsetUs })

    private fun slots(fps: Double, fromUs: Long, toUs: Long): List<Long> {
        val g = FrameGrid(fps)
        return (g.slotAtOrAfter(fromUs)..g.slotAtOrAfter(toUs)).map { g.timeOf(it) }
    }

    @Test fun offsetsOfAThirdAndMoreThanHalfASlot() {
        // frames 0.36 and 0.6 slot after the timeline's slots (a 30 fps file on a 30 fps timeline whose clip starts off them)
        for (off in listOf(0.0, 0.36, 0.6)) {
            val step = 1e6 / 30
            val f = cfr(30.0, 6.0, Math.round(off * step))
            // the clip from 0.5 s in the file, at 2 s on the timeline; freeze frames all over it
            val n = check("offset $off", f, 30.0, 1.0, 2_000_000L, 500_000L, slots(30.0, 2_000_000L, 6_000_000L))
            assertTrue(n > 100)
        }
    }

    @Test fun variableFrameRatesWithFramesBetweenTheSlots() {
        val r = Random(521)
        // a phone's variable rate: 30 fps with frames up to ±40 % of a frame off, some dropped
        val times = ArrayList<Long>()
        var t = 0.0
        while (t < 8e6) { times += Math.round(t + (r.nextDouble() - 0.5) * 0.8 * 33_333); t += if (r.nextInt(10) == 0) 66_667.0 else 33_333.0 }
        val f = File(times.sorted().distinct().toLongArray())
        check("vfr", f, 30.0, 1.0, 1_000_000L, 1_234_000L, slots(30.0, 1_000_000L, 7_000_000L))
        check("vfr at 25", f, 25.0, 1.0, 1_000_000L, 1_234_000L, slots(25.0, 1_000_000L, 7_000_000L))
    }

    @Test fun sparseFramesWithTheFrameBeforeOutsideAShortRead() {
        val r = Random(52)
        // a frame every 0.3–2.5 s (a screen recording standing still): the frame shown lies far before the slot
        val times = ArrayList<Long>()
        var t = 0L
        while (t < 30_000_000L) { times += t; t += 300_000L + r.nextLong(2_200_000L) }
        val f = File(times.toLongArray(), gop = 3)
        val reads0 = f.reads
        val n = check("sparse", f, 30.0, 1.0, 0L, 0L, slots(30.0, 0L, 28_000_000L).filterIndexed { i, _ -> i % 7 == 0 })
        assertTrue(n > 100)
        assertTrue("reads went back further than the first one", f.reads - reads0 > n)
        // the clip from inside the file: before its in point nothing is read
        check("sparse, clip from 10 s", f, 30.0, 1.0, 3_000_000L, 10_000_000L, slots(30.0, 3_000_000L, 20_000_000L).filterIndexed { i, _ -> i % 5 == 0 })
    }

    @Test fun pairsOfFramesInOneSlotAfterLongGaps() {
        // two frames 8 ms apart, then 0.4–1.4 s of nothing: the slot shows the pair's first – a read that began at the
        // second (a keyframe) and took it would show the wrong one
        val r = Random(5210)
        val times = ArrayList<Long>()
        var t = 100_000L
        while (t < 30_000_000L) { times += t; times += t + 8_000L; t += 400_000L + r.nextLong(1_000_000L) }
        for (gop in listOf(1, 2, 3)) {
            val f = File(times.toLongArray(), gop)
            check("pairs, keyframes every $gop", f, 30.0, 1.0, 0L, 0L, slots(30.0, 0L, 28_000_000L).filterIndexed { i, _ -> i % 3 == 0 })
            check("pairs on 25, keyframes every $gop", f, 25.0, 1.0, 0L, 0L, slots(25.0, 0L, 28_000_000L).filterIndexed { i, _ -> i % 3 == 0 })
        }
    }

    @Test fun otherSpeedsAndProjectRates() {
        val f30 = cfr(30.0, 20.0)
        for (speed in listOf(0.5, 2.0, 4.0, 1.5)) {
            check("30 fps at ${speed}x", f30, 30.0, speed, 1_000_000L, 2_000_000L, slots(30.0, 1_000_000L, 4_000_000L), nominalUs = Math.round(1e6 / (30 * speed)))
            check("30 fps at ${speed}x on 25", f30, 25.0, speed, 1_000_000L, 2_000_000L, slots(25.0, 1_000_000L, 4_000_000L), nominalUs = Math.round(1e6 / (30 * speed)))
        }
        // a 60 fps file on a 25 and a 24 fps timeline: two or three frames per slot, the first of the slot's is shown
        val f60 = cfr(60.0, 10.0)
        check("60 on 25", f60, 25.0, 1.0, 0L, 1_000_000L, slots(25.0, 0L, 5_000_000L), nominalUs = 16_667L)
        check("60 on 24", f60, 24.0, 1.0, 0L, 1_000_000L, slots(24.0, 0L, 5_000_000L), nominalUs = 16_667L)
        // 29.97 on 30 and the other way
        val ntsc = cfr(30_000.0 / 1001, 10.0)
        check("29.97 on 30", ntsc, 30.0, 1.0, 0L, 0L, slots(30.0, 0L, 8_000_000L))
        check("30 on 29.97", f30, 30_000.0 / 1001, 1.0, 0L, 0L, slots(30_000.0 / 1001, 0L, 8_000_000L))
    }

    @Test fun aClipsFirstFramesAndItsEnd() {
        // the freeze frame at the clip's start (no piece before it): the clip's first frame, pinned to its first slot as
        // playback pins it – an in point between two frames, off the slots
        for (off in listOf(0.0, 0.36, 0.6)) {
            val f = cfr(30.0, 6.0, Math.round(off * 33_333))
            for (inUs in listOf(500_000L, 512_000L, 520_000L, 533_000L)) {
                check("first frame, in $inUs, offset $off", f, 30.0, 1.0, 2_000_000L, inUs, listOf(2_000_000L, 2_033_333L, 2_066_667L))
            }
        }
        // the clip's last frames (its item ends ahead: kept at or after their own times) – a clip ending 0.3 s, a frame,
        // and less than a frame after the freeze frame
        // (frames on the slots too: each lies the read-ahead after its slot, where playback presents an item's last frames
        // – measured on the OnePlus (521): the clip's last slot showed its own frame, the freeze frame the one before)
        for (off in listOf(0L, 12_000L, 20_000L)) {
            val f = cfr(30.0, 6.0, off)
            for (endUs in listOf(3_300_000L, 3_033_333L, 3_020_000L, 3_010_000L)) {
                check("near the end ($endUs, offset $off)", f, 30.0, 1.0, 2_000_000L, 500_000L, slots(30.0, 2_700_000L, endUs), segEndUs = endUs)
            }
        }
        // the device case: a clip 0.8…1.8333 s of 30 fps frames, every odd one 12 ms late, frozen at its last slot (1.8 s:
        // frame 54, on its slot) – one slot of the clip left after the freeze frame
        val v36 = File(LongArray(120) { i -> Math.round(i * 1e6 / 30) + if (i % 2 == 1) 12_000L else 0L })
        check("VFR clip's last slot", v36, 30.0, 1.0, 60_833_333L, 800_000L, listOf(61_833_333L), segEndUs = 61_866_667L)
        assertEquals(1_800_000L, HoldTarget.find(pick(30.0, 1.0, 60_833_333L, 61_833_333L, 61_866_667L), 1_800_000L, 800_000L, 0L, v36.samples).us)
        // the file's start: a clip from 0
        check("from the file's start", cfr(30.0, 3.0, 4_000L), 30.0, 1.0, 0L, 0L, slots(30.0, 0L, 300_000L))
    }

    @Test fun firstAndLastFramesForTheTransitionsPadding() {
        val f = cfr(30.0, 4.0, 3_000L)
        // the handle before the file's start: the first frame
        assertEquals(3_000L, HoldTarget.find(HoldPick.From, 0L, 0L, 0L, f.samples).us)
        // past the file's end (Layers: the file's length less 1 ms): its last frame
        val md = f.times.last() + 33_333
        assertEquals(f.times.last(), HoldTarget.find(HoldPick.Last, md - 1000, 0L, 0L, f.samples).us)
        // a sparse file's last frame lies far before its end: read back until it is found
        val sparse = File(longArrayOf(0L, 3_000_000L, 9_000_000L), gop = 1)
        assertEquals(9_000_000L, HoldTarget.find(HoldPick.Last, 14_000_000L, 0L, 0L, sparse.samples).us)
        assertEquals(3_000_000L, HoldTarget.find(HoldPick.From, 2_999_500L, 0L, 0L, sparse.samples).us)
    }

    @Test fun picksComeFromThePiecesAroundTheFreezeFrame() {
        fun c(id: Long, start: Double, dur: Double, item: Long = 7, speed: Double = 1.0, hold: Double? = null, enabled: Boolean = true, reverse: Boolean = false) =
            ClipSnap(id, item, "a", start, dur, 1.0, speed, null, hold = hold, enabled = enabled, reverse = reverse)
        val hold = c(2, 4.0, 2.0, hold = 6.5)
        val left = c(1, 1.5, 2.5)
        val right = c(3, 6.0, 0.4)
        val p = HoldPicks.forClip(30.0, listOf(left, hold, right), hold) as HoldPick.Shown
        assertEquals(2_500_000L, p.backUs)
        assertEquals(400_000L, p.aheadUs)
        assertEquals(0L, p.phaseUs)
        // a piece of another file, another speed or switched off: not the clip it was cut from
        assertEquals(0L, (HoldPicks.forClip(30.0, listOf(left.copy(item = 8), hold, right), hold) as HoldPick.Shown).backUs)
        assertEquals(0L, (HoldPicks.forClip(30.0, listOf(left.copy(speed = 2.0), hold, right), hold) as HoldPick.Shown).backUs)
        assertEquals(0L, (HoldPicks.forClip(30.0, listOf(left.copy(enabled = false), hold, right), hold) as HoldPick.Shown).backUs)
        // a long piece after it: its end changes nothing (no end in the pick, the key stays when it is trimmed)
        assertEquals(Long.MAX_VALUE, (HoldPicks.forClip(30.0, listOf(left, hold, right.copy(duration = 3.0)), hold) as HoldPick.Shown).aheadUs)
        // off the slots: the freeze frame's start against its first slot
        assertEquals(10_000L - 33_333L, (HoldPicks.forClip(30.0, listOf(hold.copy(start = 4.01)), hold.copy(start = 4.01)) as HoldPick.Shown).phaseUs)
        // a reversed clip's freeze frame plays a reversed file: taken as before
        assertEquals(HoldPick.From, HoldPicks.forClip(30.0, listOf(hold.copy(reverse = true)), hold.copy(reverse = true)))
        // the pick is in the picture's key
        val u = Uri.parse("file:///x.mp4")
        val keys = setOf(FrameHolds.key(u, 6.5, pick = p), FrameHolds.key(u, 6.5, pick = p.copy(speed = 2.0)), FrameHolds.key(u, 6.5, pick = p.copy(fps = 25.0)),
            FrameHolds.key(u, 6.5, pick = p.copy(backUs = 0L)), FrameHolds.key(u, 6.5), FrameHolds.key(u, 6.5, pick = HoldPick.Last))
        assertEquals(6, keys.size)
    }

    @Test fun thePlanAndTheFreezeFramesListPickAlike() {
        // a clip cut by a freeze frame, a switched-off piece before another freeze frame: the plan plays without it
        // (playable), the list reads the timeline as it is – the picks must be the same or the picture is never found
        fun c(id: Long, start: Double, dur: Double, sourceIn: Double, hold: Double? = null, enabled: Boolean = true) =
            ClipSnap(id, 7, "a", start, dur, sourceIn, 1.0, null, hold = hold, enabled = enabled)
        val clips = listOf(c(1, 0.0, 2.0, 1.0), c(2, 2.0, 1.0, 3.0, hold = 3.0), c(3, 3.0, 2.0, 3.0),
            c(4, 5.0, 1.0, 9.0, enabled = false), c(5, 6.0, 1.0, 10.0, hold = 10.0), c(6, 7.0, 3.0, 10.0))
        val s = Snapshot(0.0, 30.0, false, false, listOf(MediaInfo(7, "a", "/a.mp4", 60.0, true, false, 1920, 1080, 30.0, null, null)),
            SequenceSnap(1920, 1080, 10.0, listOf(TrackSnap(1, "V1", false, false, clips)), emptyList()))
        val plan = LayerPlanner.plan(s) { 60.0 }!!
        val inPlan = LayerPlanner.stillSrcsOf(plan).associate { it.sec to it.pick }
        val u = Uri.parse("file:///a.mp4")
        val listed = FrameHolds.holdsOf(s) { u }.associate { it.sec to it.pick }
        assertEquals(inPlan, listed)
        assertEquals(2_000_000L, (inPlan[3.0] as HoldPick.Shown).backUs)
        // the switched-off piece doesn't count: the moving clip began at the freeze frame
        assertEquals(0L, (inPlan[10.0] as HoldPick.Shown).backUs)
        assertNotEquals(SegSrc.Still(7, 3.0), plan.layers.last().segs.first { it.clip?.id == 2L }.src)
    }
}
