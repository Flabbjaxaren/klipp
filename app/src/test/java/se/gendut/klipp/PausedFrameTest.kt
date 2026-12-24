package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import se.gendut.klipp.engine.FrameGrid
import se.gendut.klipp.engine.FrameRateEffect
import se.gendut.klipp.engine.PausedPick
import se.gendut.klipp.engine.PausedSeek

/**
 * The paused player shows the export's frame for the playhead's slot. A model of the player: a seek to a position (ms)
 * gives the frames at or after it (Media3 skips the ones before), through the main player's rule (FrameRateEffect.Streams)
 * and PausedPick; the shown frame is the first PausedPick lets through. The caller's side is Playback's (attempts from
 * PausedSeek, the second seek for a held frame, generations). The reference: the export's rule over the whole timeline.
 */
class PausedFrameTest {
    /** One segment's frames on the timeline (µs) from [segStart] s. */
    private fun frames(segStart: Double, dur: Double, srcFps: Double, speed: Double, srcIn: Double, gap: LongRange? = null, lead: Boolean = false): List<Long> {
        val out = ArrayList<Long>()
        var j = Math.ceil(srcIn * srcFps - 1e-9).toLong()
        // [lead]: as the app plays a clip – its in point on its first frame (FrameSnap), read 1 ms before it (the frames
        // then lie 1 ms / speed after the slots)
        val inS = if (lead) j / srcFps - FrameGrid.LEAD_US / 1e6 else srcIn
        while (true) {
            val f = j / srcFps
            val t = Math.round((segStart + (f - inS) / speed) * 1e6)
            if (t >= Math.round((segStart + dur) * 1e6)) break
            if (gap == null || Math.round(f * 1e6) !in gap) out += t
            j++
        }
        return out
    }

    private class Timeline(val fps: Double, val segs: List<Pair<Double, List<Long>>>) {
        val all = segs.flatMap { it.second }
        val starts = segs.map { it.first }.filter { it > 0.0 }
        val startsUs = starts.map { Math.round(it * 1e6) }.toLongArray()
        /** The export: slot → frame. */
        val export: Map<Long, Long> = run {
            val rule = FrameRateEffect.Streams(fps, startsUs, itemEnds = false)
            val shown = all.mapNotNull { t -> rule.next(t)?.let { it to t } }
            val g = FrameGrid(fps)
            val end = Math.round(segs.last().second.last() / g.stepUs)
            (0..end).associateWith { k -> shown.lastOrNull { it.first <= g.timeOf(k) + 1 }?.second ?: -1L }
        }
    }

    /** The paused player at slot [k]: what it shows, and how many seeks it took. */
    private fun paused(tl: Timeline, k: Long): Pair<Long?, Int> {
        val results = ArrayList<PausedPick.Result>()
        val pick = PausedPick { results += it }
        val g = FrameGrid(tl.fps)
        val slotSec = g.timeOf(k) / 1e6
        val segStart = tl.starts.lastOrNull { it <= slotSec + 1e-6 } ?: 0.0
        var attempt = 0; var seeks = 0; var gen = 1
        var req: PausedPick.Request; var ms: Long
        val first = PausedSeek.position(slotSec, segStart, 0, tl.fps)!!
        req = PausedPick.Request(gen, g.timeOf(k), first.second, stepUs = g.stepUs); ms = first.first
        var atStart = first.second; var pickMs = ms
        while (seeks < 6) {
            seeks++
            pick.request(req)
            pick.onFlush()
            // the seek: frames from the position on (an item's start: rounded down, the item before has no frame there)
            val from = ms * 1000
            // (the main player's rule as playback runs it: an item's last frames kept at their own time – FrameGrid.lastFrameAt)
            val rule = FrameRateEffect.Streams(tl.fps, tl.startsUs)
            results.clear()
            var shown: Long? = null
            for (t in tl.all.filter { it >= from }) {
                val d = pick.onFrame(t, rule.next(t))
                if (d == PausedPick.SHOW) { shown = t; break }
                // (held: no more frames until the next seek)
                if (d == PausedPick.HOLD) break
            }
            if (shown != null) return shown to seeks
            when (val r = results.firstOrNull() ?: return null to seeks) {
                is PausedPick.Result.Exact -> {
                    var e = Math.floorDiv(r.frameUs, 1000L) - 1
                    if (atStart) e = maxOf(e, pickMs)
                    req = PausedPick.Request(gen, g.timeOf(k), atStart, exactUs = r.frameUs, stepUs = g.stepUs); ms = e
                }
                is PausedPick.Result.Earlier -> {
                    attempt++
                    val p = PausedSeek.position(slotSec, segStart, attempt, tl.fps) ?: return null to seeks
                    req = PausedPick.Request(gen, g.timeOf(k), p.second, stepUs = g.stepUs); ms = p.first; atStart = p.second; pickMs = ms
                }
                is PausedPick.Result.Found -> return r.frameUs to seeks
            }
        }
        return null to seeks
    }

    private fun assertAllSlots(tl: Timeline, maxSeeks: Int = 3) {
        for ((k, want) in tl.export) {
            if (want < 0) continue
            val (got, seeks) = paused(tl, k)
            assertEquals("slot $k", want, got)
            assertTrue("slot $k: $seeks seeks", seeks <= maxSeeks)
        }
    }

    @Test fun thirtyFpsOnA25pTimelineEverySlot() {
        val tl = Timeline(25.0, listOf(0.0 to frames(0.0, 4.0, 30.0, 1.0, 0.513), 4.0 to frames(4.0, 2.0, 120.0, 0.25, 1.0)))
        assertAllSlots(tl)
        // the old paused picture – the first frame at or after the slot – differs on many slots (measured on the vivo)
        val g = FrameGrid(25.0)
        val naive = tl.export.keys.count { k -> tl.all.firstOrNull { it >= g.timeOf(k) } != tl.export[k] }
        assertTrue("$naive", naive > tl.export.size / 4)
    }

    @Test fun quarterSpeed120On60p() =
        assertAllSlots(Timeline(60.0, listOf(0.0 to frames(0.0, 2.0, 120.0, 0.25, 1.0), 2.0 to frames(2.0, 1.5, 119.88, 0.25, 7.0313))))

    @Test fun slotsWithoutAFrameOfTheirOwnHoldTheFrameBefore() {
        // 30 fps at 10 %: a frame every 333 ms on a 60 fps timeline – most slots hold
        assertAllSlots(Timeline(60.0, listOf(0.0 to frames(0.0, 3.0, 30.0, 0.1, 0.4))), maxSeeks = 4)
    }

    @Test fun aLongGapInAVariableFrameRateFile() {
        // 0.6 s without frames: the slots in it hold the frame before the gap
        assertAllSlots(Timeline(25.0, listOf(0.0 to frames(0.0, 3.0, 30.0, 1.0, 0.48, gap = 1_000_001L..1_599_999L))), maxSeeks = 4)
    }

    @Test fun aClipsLastFrameJustAfterItsSlot() {
        // (clips as the app plays them: frames 1 ms after their slots. The last one is shown at its own time, which is its
        // slot on screen – FrameGrid.lastFrameAt; the pick took it for the next slot's and showed the frame before: the
        // regression run's R1 at 4.52 s and 8.52 s, every phone)
        val tl = Timeline(25.0, listOf(
            0.0 to frames(0.0, 1.44, 30.0, 1.0, 0.517, lead = true),
            1.44 to frames(1.44, 1.2, 25.0, 1.0, 0.5, lead = true),
            2.64 to frames(2.64, 1.6, 50.0, 1.0, 3.01, lead = true),
            4.24 to frames(4.24, 1.92, 120.0, 0.25, 2.0, lead = true),
        ))
        assertAllSlots(tl)
    }

    @Test fun theFirstAndLastSlotsAndTheSlotsAtACut() {
        val tl = Timeline(25.0, listOf(0.0 to frames(0.0, 1.0, 30.0, 1.0, 0.513), 1.0 to frames(1.0, 1.0, 30.0, 1.0, 2.02)))
        for (k in listOf(0L, 1L, 24L, 25L, 26L, 49L)) assertEquals("slot $k", tl.export[k], paused(tl, k).first)
    }

    @Test fun anOlderSeeksResultNeverReplacesALaterOne() {
        val results = ArrayList<PausedPick.Result>()
        val pick = PausedPick { results += it }
        pick.request(PausedPick.Request(1, 400_000L, false))
        // a later seek before the first one's frames came: they belong to no request until its flush
        pick.request(PausedPick.Request(2, 800_000L, false))
        // (and no more are taken until it: nothing runs the decoder on)
        assertEquals(PausedPick.HOLD, pick.onFrame(380_000L, 400_000L))
        pick.onFlush()
        assertEquals(PausedPick.DROP, pick.onFrame(760_000L, 760_000L))
        assertEquals(PausedPick.SHOW, pick.onFrame(787_000L, 800_000L))
        assertEquals(listOf(2), results.map { it.gen })
        // after the pick the frames are held back (paused, nothing else may show); playback clears the pick
        assertEquals(PausedPick.HOLD, pick.onFrame(820_000L, 840_000L))
        pick.clear()
        assertEquals(PausedPick.SHOW, pick.onFrame(860_000L, 880_000L))
    }

    @Test fun attemptsAreBounded() {
        // three attempts, at most 2 s back, then the item's start only if within 4 s – never an unbounded scan
        var n = 0
        while (PausedSeek.position(12.0, 2.0, n, 25.0) != null) n++
        assertEquals(3, n)
        assertEquals(4000L to true, PausedSeek.position(7.0, 4.0, 3, 25.0))
        // never before the item's start: its start rounded up to the ms (6.2333 s → 6234)
        assertEquals(6234L to true, PausedSeek.position(6.2833333, 6.2333333, 0, 60.0))
        assertEquals(null, PausedSeek.position(6.2833333, 6.2333333, 1, 60.0))
        assertEquals(0L to true, PausedSeek.position(0.08, 0.0, 0, 25.0))
    }

    /**
     * F47: a pick at an edit point the player already stands on (a scrub back onto the cut it was at): the seek goes a
     * millisecond on and back, and the scan waits for both flushes – a millisecond on alone skipped the next clip's first
     * frame (on the OnePlus the next clip's second frame showed, after the pick gave up).
     */
    @Test fun aPickOnAnEditPointThePlayerStandsOnSeeksTwice() {
        assertEquals("elsewhere: straight there", 9_000L to false, PausedSeek.sameSpot(9_000, 10_000, atSegmentStart = true))
        assertEquals("on the segment's start: a millisecond on, then back", 10_000L to true, PausedSeek.sameSpot(10_000, 10_000, atSegmentStart = true))
        assertEquals("inside a segment: a millisecond back", 9_999L to false, PausedSeek.sameSpot(10_000, 10_000, atSegmentStart = false))
        // the scan with two flushes: the frames after the first flush (the seek a millisecond on) are not the scan's
        val shown = ArrayList<PausedPick.Result>()
        val pick = PausedPick { shown += it }
        val slot = 10_000_000L
        pick.request(PausedPick.Request(1, slot, atSegmentStart = true, flushes = 2, stepUs = 33_333.3))
        pick.onFlush()
        assertEquals(PausedPick.HOLD, pick.onFrame(slot + 33_333, slot + 33_333))
        assertTrue(shown.isEmpty())
        pick.onFlush()
        assertEquals(PausedPick.SHOW, pick.onFrame(slot, slot))
        assertTrue(shown.single() is PausedPick.Result.Found)
        assertEquals(slot, (shown.single() as PausedPick.Result.Found).frameUs)
    }

    /**
     * F0928: a photo at 30.4 s, its layer's player started afresh for the pick. The restart gave one flush or none; the pick
     * waited for a second one until it gave up, and the clip below stood bare.
     */
    @Test fun aRestartedPickNeedsNoCountedFlush() {
        val slot = 30_400_000L
        for (flushesBefore in 0..2) {
            val found = ArrayList<PausedPick.Result>()
            val pick = PausedPick { found += it }
            val r = PausedPick.Request(4, slot, atSegmentStart = true, stepUs = 1e6 / 30, firstSlot = true, restart = true)
            pick.request(r)
            // the start before it: its frame (mapped onto the same time) and its flushes begin nothing
            assertEquals(PausedPick.HOLD, pick.onFrame(slot + 1000, slot))
            repeat(flushesBefore) {
                pick.onFlush()
                assertEquals(PausedPick.HOLD, pick.onFrame(slot + 1000, slot))
            }
            assertTrue(found.isEmpty())
            pick.restarted(r)
            assertEquals(PausedPick.SHOW, pick.onFrame(slot + 1000, slot))
            assertEquals(slot, (found.single() as PausedPick.Result.Found).outUs)
            assertEquals(PausedPick.HOLD, pick.onFrame(slot + 34_333, slot + 33_333))
            // a flush behind the fence: the slot's frame is let through again, not held for ever
            pick.onFlush()
            assertEquals(PausedPick.SHOW, pick.onFrame(slot + 1000, slot))
        }
    }

    @Test fun anOlderRestartNeverOpensALaterPick() {
        val found = ArrayList<PausedPick.Result>()
        val pick = PausedPick { found += it }
        val first = PausedPick.Request(4, 400_000L, true, restart = true)
        // the same generation and values (a pick's next attempt): told apart all the same
        val second = first.copy()
        pick.request(first)
        pick.request(second)
        pick.restarted(first)
        assertEquals(PausedPick.HOLD, pick.onFrame(400_000L, 400_000L))
        assertTrue(found.isEmpty())
        pick.restarted(second)
        assertEquals(PausedPick.SHOW, pick.onFrame(400_000L, 400_000L))
        // left meanwhile (playback): a late word changes nothing
        pick.clear()
        pick.restarted(second)
        assertEquals(PausedPick.SHOW, pick.onFrame(433_333L, 433_333L))
        // an ordinary seek still goes by its flushes
        val plain = PausedPick.Request(5, 800_000L, true)
        pick.request(plain)
        pick.restarted(plain)
        assertEquals(PausedPick.HOLD, pick.onFrame(800_000L, 800_000L))
        pick.onFlush()
        assertEquals(PausedPick.SHOW, pick.onFrame(800_000L, 800_000L))
    }

    @Test fun anOutgoingEndFrameCannotTakeTheIncomingSlot() {
        for (fps in listOf(24000.0 / 1001, 25.0, 30000.0 / 1001, 30.0, 50.0, 60000.0 / 1001, 60.0, 120.0)) {
            val grid = FrameGrid(fps)
            val cut = grid.timeOf(339)
            val cuts = doubleArrayOf(339.0 / fps)
            val first = se.gendut.klipp.engine.CutSeek.firstSlot(cut, cuts)
            assertTrue(first)
            assertTrue(!se.gendut.klipp.engine.CutSeek.firstSlot(grid.timeOf(338), cuts))
            assertTrue(!se.gendut.klipp.engine.CutSeek.firstSlot(grid.timeOf(340), cuts))
            for (origin in listOf(0L, 123456L)) {
                val slot = cut - origin
                val found = ArrayList<PausedPick.Result>()
                val pick = PausedPick { found += it }
                pick.request(PausedPick.Request(1, slot, true, stepUs = grid.stepUs, firstSlot = first))
                pick.onFlush()
                var last = grid.timeOf(338) - origin
                for (offset in listOf(2L, 1L)) {
                    val raw = slot - 2000 * offset
                    last = FrameGrid.lastFrameAt(raw, null, slot, last, grid.stepUs, origin)
                    assertEquals(slot - offset, last)
                    assertEquals(PausedPick.DROP, pick.onFrame(raw, last))
                }
                assertTrue(found.isEmpty())
                // Incoming source timestamps can precede their mapped presentation time.
                assertEquals(PausedPick.SHOW, pick.onFrame(slot - 500, slot))
                assertEquals(slot, (found.single() as PausedPick.Result.Found).outUs)
            }
        }
    }

    @Test fun firstSlotCannotSeekBackToAnOutgoingHeldFrame() {
        val found = ArrayList<PausedPick.Result>()
        val pick = PausedPick { found += it }
        val slot = 11_300_000L
        pick.request(PausedPick.Request(1, slot, true, stepUs = 1e6 / 30, firstSlot = true))
        pick.onFlush()
        assertEquals(PausedPick.DROP, pick.onFrame(slot - 33333, slot - 33333))
        assertEquals(PausedPick.HOLD, pick.onFrame(slot + 33333, slot + 33333))
        assertTrue(found.single() is PausedPick.Result.Earlier)
    }
}
