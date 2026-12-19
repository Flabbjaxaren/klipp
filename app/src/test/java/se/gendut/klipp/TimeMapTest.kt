package se.gendut.klipp

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
import se.gendut.klipp.engine.TimeMap

/**
 * 526: the prototype that chooses frames at Klipp's item starts (TimeMap, off by default). Off it changes nothing; on,
 * only the frame CHOICE moves to the canonical time C = Kₙ + (τ − Sₙ) – per item, from that item's own mapping – and a
 * frame without one is counted (the run failed), never decided on another offset.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TimeMapTest {
    @After fun off() = TimeMap.off()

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
        assertNull(TimeMap.run("play", playback = true))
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
        // HoldPicks.of follows the switch (one video layer)
        val s = se.gendut.klipp.engine.Snapshot(0.0, 30.0, false, false, emptyList(),
            se.gendut.klipp.engine.SequenceSnap(1920, 1080, 3.0, listOf(se.gendut.klipp.engine.TrackSnap(1, "V1", false, false, listOf(before, hold))), emptyList()))
        assertEquals(off, HoldPicks.of(s)[2L])
        assertFalse(HoldPicks.media3Speed(s))
        TimeMap.enabled = true
        // (every caller – the freeze pictures' list, the layers' plan, the bridge – asks HoldPicks.media3Speed)
        assertTrue(HoldPicks.media3Speed(s))
        assertEquals(on, HoldPicks.of(s)[2L])
        // two video layers: not covered – as off
        val two = s.copy(sequence = s.sequence!!.copy(video = s.sequence!!.video + se.gendut.klipp.engine.TrackSnap(2, "V2", false, false, listOf(before.copy(id = 9)))))
        assertEquals(off, HoldPicks.of(two)[2L])
        assertFalse(HoldPicks.media3Speed(two))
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

    @Test fun playbackMapsEachFrameByItsOwnEntry() {
        TimeMap.enabled = true
        val run = TimeMap.run("play", playback = true)!!
        val a = run.item(533_333L)!!
        // period 1 starts where Media3 put it: the canonical time moves by Kₙ − Sₙ
        assertEquals(533_334L, TimeMap.mediaStartUs(1, 533_334L))
        assertEquals(0L, TimeMap.mediaStartUs(0, -499_000L))
        run.put(533_834L, TimeMap.Entry(7, 1, 1, a.n, a.startUs - 533_334L))
        assertEquals(533_833L, run.take(533_834L))
        // taken once: the same time again has no mapping – counted, the run failed
        assertNull(run.take(533_834L))
        assertEquals(1L, run.missing)
        assertTrue(run.failed)
    }

    @Test fun aSeekRemovesTheRenderersEntriesAndOlderOnesArePruned() {
        TimeMap.enabled = true
        val run = TimeMap.run("play", playback = true)!!
        run.put(100L, TimeMap.Entry(7, 1, 0, 0, 0L))
        run.put(200L, TimeMap.Entry(7, 1, 0, 0, 0L))
        run.put(300L, TimeMap.Entry(8, 1, 0, 0, 0L))
        run.purge(7)
        assertEquals(2L, run.purged)
        assertNull(run.take(200L))
        assertEquals(300L, run.take(300L))
        // (a frame dropped before the rule – its entry goes when a later one is taken)
        run.put(400L, TimeMap.Entry(8, 2, 0, 0, 0L))
        run.put(500L, TimeMap.Entry(8, 2, 0, 0, 0L))
        assertEquals(500L, run.take(500L))
        assertEquals(0, run.status().getInt("pending"))
    }

    @Test fun twoMappingsForOneTimeAreAConflict() {
        TimeMap.enabled = true
        val run = TimeMap.run("play", playback = true)!!
        run.put(100L, TimeMap.Entry(7, 1, 0, 0, 0L))
        run.put(100L, TimeMap.Entry(7, 1, 0, 0, 0L))   // the same frame offered twice: the same entry
        assertEquals(0L, run.conflicts)
        run.put(100L, TimeMap.Entry(7, 1, 1, 1, -1L))
        assertEquals(1L, run.conflicts)
        assertTrue(run.failed)
    }

    @Test fun theStatusIsTheSwitchsOwn() {
        TimeMap.on()
        TimeMap.run("play", playback = true)!!.unsupported("more than one video layer")
        assertEquals(1, TimeMap.status().getJSONArray("runs").length())
        TimeMap.off()
        assertEquals(0, TimeMap.status().getJSONArray("runs").length())
        assertNull(TimeMap.run("play", playback = true))
        TimeMap.on()
        assertEquals(0, TimeMap.status().getJSONArray("runs").length())
        assertTrue(TimeMap.run("play", playback = true)!!.active)
    }

    @Test fun anUnsupportedRunMapsNothing() {
        TimeMap.enabled = true
        val run = TimeMap.run("export", playback = false)!!
        run.unsupported("more than one video layer")
        assertNull(run.item(0L))
        assertFalse(run.active)
        assertEquals("more than one video layer", run.status().getString("unsupported"))
    }

    @Test fun theExportsFillChoosesAtTheCanonicalTimeAndKeepsTheFramesOwnForTheEffects() {
        TimeMap.enabled = true
        val run = TimeMap.run("export", playback = false)!!
        fun planner(m: TimeMap.Item?) = FillPlanner(30.0, 0L, 2_066_667L, segStartUs = 1_066_667L, nominalUs = 16_667L, timeMap = m)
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
        assertFalse(run.failed)
        assertEquals(item2.size.toLong(), run.mapped)
    }

    @Test fun anExportItemWithoutItsOffsetFailsTheRun() {
        TimeMap.enabled = true
        val run = TimeMap.run("export", playback = false)!!
        val p = FillPlanner(30.0, 0L, 2_066_667L, segStartUs = 1_066_667L, nominalUs = 16_667L, timeMap = run.item(1_066_667L)!!)
        val plain = FillPlanner(30.0, 0L, 2_066_667L, segStartUs = 1_066_667L, nominalUs = 16_667L)
        // decided on its own time (as without the prototype) – and said: missing, failed
        assertEquals(plain.next(1_067_668L).toList(), p.next(1_067_668L).toList())
        assertEquals(1L, run.missing)
        assertTrue(run.failed)
        assertTrue(run.status().getString("first_problem").contains("no offset"))
    }
}
