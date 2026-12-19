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
import se.gendut.klipp.engine.SourceIds
import se.gendut.klipp.engine.FrameSnap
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
    private fun truth(f: File, fps: Double, speed: Double, segStartUs: Long, inRawUs: Long, tUs: Long, segEndUs: Long, nominalUs: Long,
                      /** false: the in point as it is (FrameSnap had no answer – the file couldn't be read there). */
                      snap: Boolean = true): Long? {
        val snapped = if (!snap) inRawUs else f.times.firstOrNull { it >= inRawUs - 1000 } ?: return null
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

    /**
     * The pick HoldPicks gives a freeze frame at [tUs] cut from a clip [segStartUs]…[segEndUs] with in point [inRawUs] (what
     * the engine's insert leaves: the piece before it from the in point, the freeze frame and the piece after it at the
     * source time the playhead had).
     */
    private fun pick(fps: Double, speed: Double, segStartUs: Long, tUs: Long, segEndUs: Long, inRawUs: Long): HoldPick.Shown {
        val holdLen = 2.0
        val t = tUs / 1e6
        val sec = (inRawUs + Math.round((tUs - segStartUs) * speed)) / 1e6
        val clips = ArrayList<ClipSnap>()
        if (tUs > segStartUs) clips += ClipSnap(1, 7, "a", segStartUs / 1e6, t - segStartUs / 1e6, inRawUs / 1e6, speed, null)
        val hold = ClipSnap(2, 7, "a", t, holdLen, sec, speed, null, hold = sec)
        clips += hold
        if (segEndUs != Long.MAX_VALUE) clips += ClipSnap(3, 7, "a", t + holdLen, (segEndUs - tUs) / 1e6, sec, speed, null)
        return HoldPicks.forClip(fps, clips, hold) as HoldPick.Shown
    }

    /** Checks the windowed choice against [truth] at many freeze frame times. */
    private fun check(what: String, f: File, fps: Double, speed: Double, segStartUs: Long, inRawUs: Long, times: List<Long>, segEndUs: Long = Long.MAX_VALUE,
                      nominalUs: Long = 0L): Int {
        var n = 0
        val clipEnd = segEndUs
        for (tUs in times) {
            if (tUs < segStartUs || (clipEnd != Long.MAX_VALUE && tUs >= clipEnd)) continue
            val p = pick(fps, speed, segStartUs, tUs, segEndUs, inRawUs)
            val secUs = inRawUs + Math.round((tUs - segStartUs) * speed)
            // the pick carries the clip's own in point (the freeze frame's source time when no piece is before it)
            assertEquals("$what: the clip's in point in the pick", if (tUs > segStartUs) inRawUs else secUs, p.inUs)
            val snapped = f.times.first { it >= p.inUs - 1000 }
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

    /**
     * 522 (review of 521): the freeze frame's in point is FrameSnap's own answer for the clip – what playback and the export
     * play the clip from – not a reading of its own, which threw when Android's reader failed on a file Media3 reads. Read
     * now when not read yet; a failed read keeps the raw in point, as the clip has it, and is not read again; an answer
     * belongs to the file's generation. Each time the freeze frame is the frame the moving clip shows.
     */
    @Test fun theInPointIsFrameSnapsOwnAnswer() {
        val c = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        SourceIds.resetForTest(c.filesDir)
        FrameSnap.clearForTest()
        val u = Uri.parse("file:///nowhere/snap.mp4")
        // frames 0.6 of a slot after the slots: on the in point's first frame they lie on the slots, from the raw in point
        // each lies past the middle – the slot then shows another frame
        val f = cfr(30.0, 6.0, 20_000L)
        val segStart = 2_000_000L
        val inRaw = 500_000L
        val t = 2_266_667L
        val p = pick(30.0, 1.0, segStart, t, 3_000_000L, inRaw)
        val secUs = inRaw + (t - segStart)
        val snappedFrame = truth(f, 30.0, 1.0, segStart, inRaw, t, 3_000_000L, 0L)
        val rawFrame = truth(f, 30.0, 1.0, segStart, inRaw, t, 3_000_000L, 0L, snap = false)
        assertNotEquals("the case tells the two in points apart", snappedFrame, rawFrame)
        // the moving clip's frame: its in point as playback's FrameSnap.clip gives it, then the rule
        fun moving(): Long? {
            val clip = ClipSnap(1, 7, "a", segStart / 1e6, 1.0, inRaw / 1e6, 1.0, null)
            val inUs = Math.round(FrameSnap.clip(clip, u).sourceIn * 1e6)
            return truth(f, 30.0, 1.0, segStart, inUs, t, 3_000_000L, 0L, snap = false)
        }
        fun frozen() = FrameHolds.targetOf(c, u, secUs / 1e6, p, f.samples).us
        var calls = 0
        val firstFrame = f.times.first { it >= inRaw - 1000 }
        val reads = { _: android.content.Context, _: Uri, _: Long -> calls++; firstFrame }
        val fails = { _: android.content.Context, _: Uri, _: Long -> calls++; throw java.io.IOException("the phone's reader can't open it") }
        try {
            // not read yet: read now (once), kept – playback then has the same in point
            FrameSnap.probe = reads
            assertEquals(FrameSnap.Answer.NotRead, FrameSnap.answer(u, inRaw))
            assertEquals(snappedFrame, frozen())
            assertEquals(1, calls)
            assertEquals(snappedFrame, moving())
            assertEquals(snappedFrame, frozen())
            assertEquals("read once", 1, calls)
            // a read that throws: the raw in point, as the clip plays – and not read again (playback keeps the failure too)
            FrameSnap.clearForTest(); calls = 0
            FrameSnap.probe = fails
            assertEquals(rawFrame, frozen())
            assertEquals(FrameSnap.Answer.Failed, FrameSnap.answer(u, inRaw))
            assertEquals(rawFrame, moving())
            FrameSnap.probe = reads
            assertEquals("a failure kept", rawFrame, frozen())
            assertEquals(1, calls)
            // the file changed (a new generation): read again
            SourceIds.accept(c, u, "a")
            FrameSnap.clearForTest(); calls = 0
            FrameSnap.probe = fails
            assertEquals(rawFrame, frozen())
            SourceIds.accept(c, u, "b")
            assertEquals(FrameSnap.Answer.NotRead, FrameSnap.answer(u, inRaw))
            FrameSnap.probe = reads
            assertEquals(snappedFrame, frozen())
            assertEquals(snappedFrame, moving())
            assertEquals(2, calls)
            // 523: an answer read for an in point a µs away is another clip's – not taken: the freeze frame asks for its own
            // clip's in point (here that read fails: the raw in point, as the clip plays)
            FrameSnap.clearForTest(); calls = 0
            assertEquals(firstFrame, FrameSnap.inPointUs(c, u, inRaw + 1))
            FrameSnap.probe = fails
            assertEquals(rawFrame, frozen())
            assertEquals(rawFrame, moving())
            assertEquals(2, calls)
        } finally {
            FrameSnap.probe = { cx, uu, tt -> FrameSnap.firstFrameUs(cx, uu, tt) }
            FrameSnap.clearForTest()
            SourceIds.resetForTest()
        }
    }

    /**
     * 522 diagnosis (no rule change): the 60→30 freeze frame that differed on the phone (N521 n30, clip n_60 from 0.5 s at
     * 50.733333 s, freeze at slot 1537 = 51.233333 s). The freeze frame's rule (ShownRule) takes frame 60 (1.000000 s);
     * the moving clip shows frame 59 when its frames reach the frame rule 2 µs late – the trace on the phone saw them
     * 2 µs late (the composition began the item at 50733335, Klipp's start for it is 50733333). Here: which frame the
     * moving clip shows when its frames come δ µs off Klipp's start, at the three slot phases of 60→30 and late in a
     * long film. Documents the tie's margin; it changes nothing.
     */
    @Test fun aSixtyToThirtyTieTurnsOnMicroseconds() {
        // the file's frame times as Media3 reads them (time base 1/15360, scaled down to whole µs)
        val f = File(LongArray(240) { k -> k * 256L * 1_000_000L / 15_360L })
        val fps = 30.0
        fun moving(segStartUs: Long, inUs: Long, tUs: Long, deltaUs: Long): Long? {
            val clipStart = inUs - minOf(1000L, inUs)
            val rule = FrameRateEffect.Streams(fps, LongArray(0), segStartUs, longArrayOf(0L, 0L), itemEnds = false)
            var best: Long? = null
            for (s in f.times) {
                if (s < clipStart) continue
                val tau = segStartUs + (s - clipStart) + deltaUs
                val out = rule.next(tau - segStartUs) ?: continue
                if (out + segStartUs <= tUs) best = s
            }
            return best
        }
        val deltas = longArrayOf(-50, -10, -2, -1, 0, 1, 2, 10, 50)
        val table = StringBuilder("segStart in t | ShownRule | moving clip at δ = ${deltas.joinToString(" ")} µs\n")
        // (segment start, in point, freeze frame's slot): the phone's case, its neighbours one and two slots on (the
        // other two phases of 60→30), and the same an hour later
        val cases = listOf(
            Triple(50_733_333L, 500_000L, 51_233_333L), Triple(50_766_667L, 500_000L, 51_266_667L), Triple(50_800_000L, 500_000L, 51_300_000L),
            Triple(3_650_733_333L, 500_000L, 3_651_233_333L),
        )
        val flips = ArrayList<Long?>()
        for ((segStart, inUs, t) in cases) {
            val p = pick(fps, 1.0, segStart, t, Long.MAX_VALUE, inUs)
            val secUs = inUs + (t - segStart)
            val shownRule = HoldTarget.find(p, secUs, inUs, 0L, f.samples).us
            val row = deltas.map { moving(segStart, inUs, t, it) }
            table.append("$segStart $inUs $t | $shownRule | ${row.joinToString(" ")}\n")
            // with the time bases alike the two rules agree
            assertEquals("δ = 0 at $t", shownRule, row[deltas.indexOf(0)])
            flips += deltas.filter { it >= 0 }.firstOrNull { moving(segStart, inUs, t, it) != shownRule }
        }
        println(table)
        // the phone's case: one µs late still shows frame 60, two µs late frame 59 – the trace's 2 µs
        assertEquals(1_000_000L, moving(50_733_333L, 500_000L, 51_233_333L, 1))
        assertEquals(983_333L, moving(50_733_333L, 500_000L, 51_233_333L, 2))
        assertEquals("the same margin an hour later (nothing in the rule adds up)", flips[0], flips[3])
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
        assertEquals(1_800_000L, HoldTarget.find(pick(30.0, 1.0, 60_833_333L, 61_833_333L, 61_866_667L, 800_000L), 1_800_000L, 800_000L, 0L, v36.samples).us)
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
            FrameHolds.key(u, 6.5, pick = p.copy(backUs = 0L)), FrameHolds.key(u, 6.5), FrameHolds.key(u, 6.5, pick = HoldPick.Last),
            FrameHolds.key(u, 6.5, pick = p.copy(inUs = p.inUs + 1)))
        assertEquals(7, keys.size)
        // the moving clip's in point as the timeline has it (523)
        assertEquals(1_000_000L, p.inUs)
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

    /**
     * 523 (review of 522): an answer read while the file changed (its generation rose during the read) is the old
     * content's: not kept for the new generation, and not used by the call that read it – the freeze frame fails instead
     * of holding a frame chosen by it. The export's await reads again for the new generation.
     */
    @Test fun aFileChangedDuringTheReadIsNotTheNewOnesAnswer() {
        val c = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        SourceIds.resetForTest(c.filesDir)
        FrameSnap.clearForTest()
        val u = Uri.parse("file:///nowhere/changing.mp4")
        val f = cfr(30.0, 6.0, 20_000L)
        val segStart = 2_000_000L
        val inRaw = 500_000L
        val t = 2_266_667L
        val p = pick(30.0, 1.0, segStart, t, 3_000_000L, inRaw)
        val secUs = inRaw + (t - segStart)
        val firstFrame = f.times.first { it >= inRaw - 1000 }
        var calls = 0
        var gen = 0
        // the file is replaced while its frame time is read (a new generation before the read returns)
        val changing = { cx: android.content.Context, uu: Uri, _: Long -> calls++; SourceIds.accept(cx, uu, "content ${++gen}"); firstFrame }
        try {
            SourceIds.accept(c, u, "content 0")
            FrameSnap.probe = changing
            try {
                FrameSnap.inPointUs(c, u, inRaw)
                org.junit.Assert.fail("the old content's answer was used")
            } catch (e: FrameSnap.SourceChanged) { }
            assertEquals("the new generation: not read", FrameSnap.Answer.NotRead, FrameSnap.answer(u, inRaw))
            // the freeze frame: no frame chosen by the old content's answer
            try {
                FrameHolds.targetOf(c, u, secUs / 1e6, p, f.samples)
                org.junit.Assert.fail("a freeze frame chosen by the old content's answer")
            } catch (e: FrameSnap.SourceChanged) { }
            assertEquals(FrameSnap.Answer.NotRead, FrameSnap.answer(u, inRaw))
            // playback has nothing either (the raw in point until it is read for the new content)
            val clip = ClipSnap(1, 7, "a", segStart / 1e6, 1.0, inRaw / 1e6, 1.0, null)
            assertEquals(inRaw / 1e6, FrameSnap.clip(clip, u).sourceIn, 0.0)
            // the export's await: read again for the new generation (here it changes every time: a few rounds, nothing kept)
            val snap = Snapshot(0.0, 30.0, false, false, emptyList(),
                SequenceSnap(1920, 1080, 10.0, listOf(TrackSnap(1, "V1", false, false, listOf(clip))), emptyList()))
            calls = 0
            kotlinx.coroutines.runBlocking { FrameSnap.await(c, snap) { u } }
            assertEquals("read again, at most three rounds", 3, calls)
            assertEquals(FrameSnap.Answer.NotRead, FrameSnap.answer(u, inRaw))
            // once the file holds still: read and kept for its generation, the freeze frame is the moving clip's
            FrameSnap.probe = { _, _, _ -> calls++; firstFrame }
            kotlinx.coroutines.runBlocking { FrameSnap.await(c, snap) { u } }
            assertEquals(FrameSnap.Answer.At(firstFrame), FrameSnap.answer(u, inRaw))
            val moving = truth(f, 30.0, 1.0, segStart, Math.round(FrameSnap.clip(clip, u).sourceIn * 1e6), t, 3_000_000L, 0L, snap = false)
            assertEquals(moving, FrameHolds.targetOf(c, u, secUs / 1e6, p, f.samples).us)
        } finally {
            FrameSnap.probe = { cx, uu, tt -> FrameSnap.firstFrameUs(cx, uu, tt) }
            FrameSnap.clearForTest()
            SourceIds.resetForTest()
        }
    }

    /**
     * 523 (review of 522): two clips of one file with in points a µs apart – 500000 and 500001: read from 499000 and 499001,
     * a frame at 499000 is the first one's and not the second's – each freeze frame takes its own clip's answer, whichever
     * was read first; the freeze frame is the frame its moving clip shows.
     */
    @Test fun nearbyInPointsOfOneFileKeepTheirOwnAnswers() {
        val c = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        SourceIds.resetForTest(c.filesDir)
        val u = Uri.parse("file:///nowhere/two.mp4")
        // 30 fps frames with one at exactly 499000 µs
        val f = cfr(30.0, 6.0, 499_000L - Math.round(14 * 1e6 / 30))
        assertTrue(499_000L in f.times)
        val segStart = 2_000_000L
        val t = 2_266_667L
        val ins = listOf(500_000L, 500_001L)
        var calls = 0
        FrameSnap.probe = { _, _, inUs -> calls++; FrameSnap.firstAtOrAfter(f.times.asSequence(), inUs - 1000) }
        try {
            fun moving(inRaw: Long): Long? {
                val clip = ClipSnap(1, 7, "a", segStart / 1e6, 1.0, inRaw / 1e6, 1.0, null)
                return truth(f, 30.0, 1.0, segStart, Math.round(FrameSnap.clip(clip, u).sourceIn * 1e6), t, 3_000_000L, 0L, snap = false)
            }
            fun frozen(inRaw: Long) = FrameHolds.targetOf(c, u, (inRaw + (t - segStart)) / 1e6, pick(30.0, 1.0, segStart, t, 3_000_000L, inRaw), f.samples).us
            for (order in listOf(ins, ins.reversed())) {
                FrameSnap.clearForTest(); calls = 0
                val got = order.associateWith { frozen(it) }
                // playback and the export read each clip's own (FrameSnap.await, as for an export): then the moving clips' frames
                val both = ins.mapIndexed { i, inRaw -> ClipSnap(10L + i, 7, "a", 10.0 * i, 1.0, inRaw / 1e6, 1.0, null) }
                kotlinx.coroutines.runBlocking { FrameSnap.await(c, Snapshot(0.0, 30.0, false, false, emptyList(),
                    SequenceSnap(1920, 1080, 30.0, listOf(TrackSnap(1, "V1", false, false, both)), emptyList()))) { u } }
                assertEquals(FrameSnap.Answer.At(499_000L), FrameSnap.answer(u, 500_000L))
                assertEquals(FrameSnap.Answer.At(499_000L + 33_333L), FrameSnap.answer(u, 500_001L))
                for (inRaw in ins) assertEquals("in $inRaw, read order $order", moving(inRaw), got[inRaw])
                assertNotEquals("the case tells the two clips apart", got[500_000L], got[500_001L])
                assertEquals("each clip's own read, once", 2, calls)
            }
        } finally {
            FrameSnap.probe = { cx, uu, tt -> FrameSnap.firstFrameUs(cx, uu, tt) }
            FrameSnap.clearForTest()
            SourceIds.resetForTest()
        }
    }

    /**
     * 523: the same choice all the way – the timeline as it is → FrameSnap's moved copies for the preview (the proxy's first
     * frames) and the export (the original's) → the plan's picks and the freeze frames' list ([FrameHolds.holdsOf]) → the
     * picture's key: one pick, carrying the clip's raw in point, in all of them; each picture's in point is what the moving
     * clip plays from in that composition. A changed raw in point is another pick and another picture.
     */
    @Test fun theRawInPointGoesThroughPlanListAndKey() {
        val c = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        SourceIds.resetForTest(c.filesDir)
        FrameSnap.clearForTest()
        val orig = Uri.parse("file:///nowhere/orig.mp4")
        val proxy = Uri.parse("file:///nowhere/orig.proxy.mp4")
        // the proxy's frames 12 ms later than the original's: FrameSnap moves the in point differently for each
        val fo = cfr(30.0, 20.0, 3_000L)
        val fp = cfr(30.0, 20.0, 15_000L)
        FrameSnap.probe = { _, uu, inUs -> FrameSnap.firstAtOrAfter((if (uu == proxy) fp else fo).times.asSequence(), inUs - 1000) }
        fun clip(id: Long, start: Double, dur: Double, sourceIn: Double, hold: Double? = null, enabled: Boolean = true) =
            ClipSnap(id, 7, "a", start, dur, sourceIn, 1.0, null, hold = hold, enabled = enabled)
        fun snapshot(clips: List<ClipSnap>) = Snapshot(0.0, 30.0, false, false, listOf(MediaInfo(7, "a", "/a.mp4", 60.0, true, false, 1920, 1080, 30.0, null, null)),
            SequenceSnap(1920, 1080, 10.0, listOf(TrackSnap(1, "V1", false, false, clips)), emptyList()))
        // a clip from 1.0005 s cut at 2.0 s by a freeze frame (source 3.0005 s), the piece after it
        val raw = snapshot(listOf(clip(1, 0.0, 2.0, 1.0005), clip(2, 2.0, 1.0, 3.0005, hold = 3.0005), clip(3, 3.0, 2.0, 3.0005)))
        try {
            for (u in listOf(orig, proxy)) for (cl in raw.sequence!!.video[0].clips.filter { it.hold == null }) FrameSnap.inPointUs(c, u, Math.round(cl.sourceIn * 1e6))
            val forPreview = FrameSnap.snapshot(raw) { proxy }
            val forExport = FrameSnap.snapshot(raw) { orig }
            assertNotEquals("the two compositions move the in point differently", forPreview.sequence!!.video[0].clips[0].sourceIn, forExport.sequence!!.video[0].clips[0].sourceIn)
            fun picks(s: Snapshot): Pair<Map<Double, HoldPick>, Map<Double, HoldPick>> =
                LayerPlanner.stillSrcsOf(LayerPlanner.plan(s) { 60.0 }!!).associate { it.sec to it.pick } to FrameHolds.holdsOf(s) { orig }.associate { it.sec to it.pick }
            val (planRaw, listRaw) = picks(raw)
            assertEquals(planRaw, listRaw)
            for (s in listOf(forPreview, forExport)) {
                val (plan, list) = picks(s)
                assertEquals(planRaw, plan)
                assertEquals(planRaw, list)
            }
            val p = planRaw[3.0005] as HoldPick.Shown
            assertEquals(1_000_500L, p.inUs)
            assertEquals(FrameHolds.key(orig, 3.0005, pick = p), FrameHolds.key(orig, 3.0005, pick = (picks(forExport).second[3.0005])!!))
            // each composition's picture: chosen with the in point its moving clip plays from there
            for ((u, s, f) in listOf(Triple(proxy, forPreview, fp), Triple(orig, forExport, fo))) {
                val movingIn = Math.round(s.sequence!!.video[0].clips[0].sourceIn * 1e6)
                assertEquals(movingIn, FrameSnap.inPointUs(c, u, p.inUs))
                val moving = truth(f, 30.0, 1.0, 0L, movingIn, 2_000_000L, Long.MAX_VALUE, 0L, snap = false)
                assertEquals("$u", moving, FrameHolds.targetOf(c, u, 3.0005, p, f.samples).us)
            }
            // the raw in point changed (a µs): another pick, another picture
            val moved = snapshot(listOf(clip(1, 0.0, 2.0, 1.000501), clip(2, 2.0, 1.0, 3.0005, hold = 3.0005), clip(3, 3.0, 2.0, 3.0005)))
            val p2 = picks(moved).first[3.0005] as HoldPick.Shown
            assertEquals(1_000_501L, p2.inUs)
            assertNotEquals(p.tag, p2.tag)
            assertNotEquals(FrameHolds.key(orig, 3.0005, pick = p), FrameHolds.key(orig, 3.0005, pick = p2))
        } finally {
            FrameSnap.probe = { cx, uu, tt -> FrameSnap.firstFrameUs(cx, uu, tt) }
            FrameSnap.clearForTest()
            SourceIds.resetForTest()
        }
    }

    /**
     * 523: with no moving piece before the freeze frame – none, or one switched off – the pick's in point is the freeze
     * frame's own source time, and only that is asked: an answer read for an in point a µs away (another clip's) is
     * never borrowed.
     */
    @Test fun noPieceBeforeBorrowsNoNearbyAnswer() {
        val c = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        SourceIds.resetForTest(c.filesDir)
        FrameSnap.clearForTest()
        val u = Uri.parse("file:///nowhere/alone.mp4")
        val f = cfr(30.0, 6.0, 499_000L - Math.round(14 * 1e6 / 30))
        val asked = ArrayList<Long>()
        FrameSnap.probe = { _, _, inUs -> asked += inUs; FrameSnap.firstAtOrAfter(f.times.asSequence(), inUs - 1000) }
        fun cl(id: Long, start: Double, dur: Double, sourceIn: Double, hold: Double? = null, enabled: Boolean = true) =
            ClipSnap(id, 7, "a", start, dur, sourceIn, 1.0, null, hold = hold, enabled = enabled)
        try {
            val hold = cl(2, 2.0, 1.0, 0.5, hold = 0.5)
            for (before in listOf(null, cl(1, 1.0, 1.0, 0.499999, enabled = false))) {
                FrameSnap.clearForTest(); asked.clear()
                // another clip's answer a µs away (its first frame is another one)
                FrameSnap.inPointUs(c, u, 500_001L)
                val p = HoldPicks.forClip(30.0, listOfNotNull(before, hold, cl(3, 3.0, 2.0, 0.5)), hold) as HoldPick.Shown
                assertEquals(0L, p.backUs)
                assertEquals(500_000L, p.inUs)
                FrameHolds.targetOf(c, u, 0.5, p, f.samples)
                assertEquals("its own in point read, the neighbour's not taken", listOf(500_001L, 500_000L), asked)
                assertEquals(FrameSnap.Answer.At(499_000L), FrameSnap.answer(u, 500_000L))
            }
        } finally {
            FrameSnap.probe = { cx, uu, tt -> FrameSnap.firstFrameUs(cx, uu, tt) }
            FrameSnap.clearForTest()
            SourceIds.resetForTest()
        }
    }

    /**
     * 525 (review of 523/524): the freeze frame's rule runs at its own slot on the project's grid ([HoldPick.Shown.slot]).
     * 522–524 ran it at a normalized slot (ShownRule.K0); the slots' times are rounded to whole µs on the absolute grid, so
     * relative to the freeze frame they lay 1 µs otherwise there (30, 24, 60, 29.97 as the number: the step isn't a whole µs
     * nor periodic with a short period). Here, through the timeline's own path (clips → HoldPicks.forClip → HoldTarget.find),
     * freeze frames at clip starts on every slot phase against playback's rule run over every frame from the clip's start
     * (truth): none may differ. The normalized slot's choices are counted beside them, for the record (60p on 30p and on
     * 29.97: 832 of 5760).
     */
    @Test fun theFreezeFramesOwnSlotIsPlaybacksChoice() {
        val table = StringBuilder("fps file | cases | own slot ≠ truth | K0 ≠ truth | first K0 case (segStart in t: K0 own truth)\n")
        fun run(fps: Double, fileName: String, times: LongArray): Pair<Int, Int> {
            val f = File(times)
            val g = FrameGrid(fps)
            var n = 0; var k0Off = 0; var ownOff = 0; var first: String? = null
            for (m in 30L..35L) for (i in 0 until 40) for (j in 1L..24L) {
                val segStart = g.timeOf(m)
                val inRaw = f.times[i] + 1000
                val t = g.timeOf(m + j)
                val p = pick(fps, 1.0, segStart, t, Long.MAX_VALUE, inRaw)
                assertEquals("the pick's slot is the freeze frame's own", m + j, p.slot)
                val snapped = f.times.first { it >= p.inUs - 1000 }
                val own = HoldTarget.find(p, inRaw + (t - segStart), snapped, 0L, f.samples).us
                val atK0 = HoldTarget.ShownRule(p, snapped, 0L, slot = HoldTarget.ShownRule.K0).find(f.samples).us
                val want = truth(f, fps, 1.0, segStart, inRaw, t, Long.MAX_VALUE, 0L)
                n++
                if (own != want) ownOff++
                if (atK0 != want) { k0Off++; if (first == null) first = "$segStart $inRaw $t: $atK0 $own $want" }
            }
            table.append("$fps $fileName | $n | $ownOff | $k0Off | ${first ?: "-"}\n")
            return ownOff to k0Off
        }
        val f60us = LongArray(600) { k -> Math.round(k * 1e6 / 60) }
        val f60tb = LongArray(600) { k -> k * 256L * 1_000_000L / 15_360L }
        val f48 = LongArray(600) { k -> Math.round(k * 1e6 / 48) }
        val f50 = LongArray(600) { k -> k * 20_000L }
        val f5994 = LongArray(600) { k -> Math.round(k * 1001e6 / 60_000) }
        val rows = listOf(
            run(30.0, "60p µs", f60us), run(30.0, "60p tb15360", f60tb), run(24.0, "48p", f48), run(25.0, "50p", f50),
            run(30_000.0 / 1001, "59.94p", f5994),
            // a project's 29.97 is often the number itself (FRAME_RATES, standardFps), not 30000/1001: another grid
            run(29.97, "59.94p", f5994),
        )
        println(table)
        for (r in rows) assertEquals("own slot ≠ truth\n$table", 0, r.first)
        // the cases the normalized slot got wrong are among those checked (the test would have caught it)
        assertTrue("K0 cases present\n$table", rows[0].second > 0 && rows[5].second > 0)
    }

    /**
     * 525: a freeze frame moved by a frame has another pick and another picture (its rule runs at another slot) – each
     * playback's frame at its place; moved back, the first pick and picture again. Both 29.97s.
     */
    @Test fun aFreezeFrameMovedAFrameAndBack() {
        for ((fps, f) in listOf(30.0 to cfr(60.0, 20.0), 29.97 to File(LongArray(1200) { k -> Math.round(k * 1001e6 / 60_000) }),
                30_000.0 / 1001 to File(LongArray(1200) { k -> Math.round(k * 1001e6 / 60_000) }))) {
            val g = FrameGrid(fps)
            val u = Uri.parse("file:///nowhere/moved.mp4")
            val inRaw = f.times[7] + 1000
            fun at(m: Long, j: Long): Pair<HoldPick.Shown, Long> {
                val segStart = g.timeOf(m); val t = g.timeOf(m + j)
                val p = pick(fps, 1.0, segStart, t, Long.MAX_VALUE, inRaw)
                val snapped = f.times.first { it >= p.inUs - 1000 }
                val got = HoldTarget.find(p, inRaw + (t - segStart), snapped, 0L, f.samples).us
                assertEquals("$fps at slot ${m + j}", truth(f, fps, 1.0, segStart, inRaw, t, Long.MAX_VALUE, 0L), got)
                return p to got
            }
            for (m in 30L..32L) {
                val (p0, _) = at(m, 10)
                // the whole of it a frame later (the moving piece and the freeze frame): another slot, another picture
                val (p1, _) = at(m + 1, 10)
                assertNotEquals(p0.slot, p1.slot)
                assertNotEquals(p0.tag, p1.tag)
                assertNotEquals(FrameHolds.key(u, 1.0, pick = p0), FrameHolds.key(u, 1.0, pick = p1))
                // the freeze frame a frame later in the same piece
                val (p2, _) = at(m, 11)
                assertNotEquals(FrameHolds.key(u, 1.0, pick = p0), FrameHolds.key(u, 1.0, pick = p2))
                // back: the same pick and the same picture as before
                val (back, _) = at(m, 10)
                assertEquals(p0, back)
                assertEquals(FrameHolds.key(u, 1.0, pick = p0), FrameHolds.key(u, 1.0, pick = back))
            }
        }
    }

    /** 525: the project's frame rate changed – the same clips, another grid: another pick, each its rate's playback frame. */
    @Test fun theProjectRateChangesThePick() {
        val f = cfr(60.0, 20.0)
        val u = Uri.parse("file:///nowhere/rate.mp4")
        val inRaw = f.times[5] + 1000
        val segStart = 1_000_000L; val t = 1_400_000L
        val picks = listOf(30.0, 25.0, 29.97, 30_000.0 / 1001, 24.0).map { fps ->
            val p = pick(fps, 1.0, segStart, t, Long.MAX_VALUE, inRaw)
            val snapped = f.times.first { it >= p.inUs - 1000 }
            assertEquals("$fps", truth(f, fps, 1.0, segStart, inRaw, t, Long.MAX_VALUE, 0L), HoldTarget.find(p, inRaw + (t - segStart), snapped, 0L, f.samples).us)
            p
        }
        assertEquals("every rate its own picture", picks.size, picks.map { FrameHolds.key(u, 1.4, pick = it) }.toSet().size)
    }

    /**
     * 525: a part render (a pre-rendered piece, LayerPlanner.slice: its composition starts at the part's start, its origin)
     * holds the same pick as the whole timeline, the freeze frames' list and every other part – whatever the origin, on a
     * slot or between two. The slot is the project's, counted from the timeline's 0.
     */
    @Test fun aPartRenderPicksAsTheWholeTimeline() {
        for (fps in listOf(30.0, 29.97, 30_000.0 / 1001, 25.0)) {
            fun clip(id: Long, start: Double, dur: Double, sourceIn: Double, hold: Double? = null) =
                ClipSnap(id, 7, "a", start, dur, sourceIn, 1.0, null, hold = hold)
            val g = FrameGrid(fps)
            val cut = g.timeOf(61) / 1e6
            val s = Snapshot(0.0, fps, false, false, listOf(MediaInfo(7, "a", "/a.mp4", 60.0, true, false, 1920, 1080, 60.0, null, null)),
                SequenceSnap(1920, 1080, 10.0, listOf(TrackSnap(1, "V1", false, false,
                    listOf(clip(1, 0.0, cut, 1.0005), clip(2, cut, 1.0, 1.0005 + cut, hold = 1.0005 + cut), clip(3, cut + 1.0, 2.0, 1.0005 + cut)))), emptyList()))
            val whole = LayerPlanner.plan(s) { 60.0 }!!
            val wholePicks = LayerPlanner.stillSrcsOf(whole).map { it.pick }.distinct()
            assertEquals(1, wholePicks.size)
            val p = wholePicks[0] as HoldPick.Shown
            assertEquals("the project's slot", 61L, p.slot)
            assertEquals(listOf(p), FrameHolds.holdsOf(s) { Uri.parse("file:///nowhere/a.mp4") }.map { it.pick }.distinct())
            // parts starting on the timeline's 0, on a slot, between two slots, at the freeze frame's start and inside it
            for (a in listOf(0.0, g.timeOf(45) / 1e6, g.timeOf(45) / 1e6 + 0.0123, cut, cut + 0.3)) {
                val part = LayerPlanner.slice(whole, a, cut + 0.9)
                assertEquals("origin $a at $fps", listOf<HoldPick>(p), LayerPlanner.stillSrcsOf(part).map { it.pick }.distinct())
            }
        }
    }
}
