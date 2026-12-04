package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import se.gendut.klipp.engine.AudioPlanner
import se.gendut.klipp.engine.ClipSnap
import se.gendut.klipp.engine.Kf
import se.gendut.klipp.engine.KfEase
import se.gendut.klipp.engine.KfKeys
import se.gendut.klipp.engine.TrackSnap
import se.gendut.klipp.engine.handleEase
import se.gendut.klipp.engine.TICKS_PER_SECOND
import se.gendut.klipp.engine.at
import se.gendut.klipp.engine.ease
import se.gendut.klipp.engine.mediaTicksAt
import se.gendut.klipp.engine.secToTicks

/**
 * Keyframes on a reversed clip evaluate as the engine does. The engine keeps a clip's keyframes in media time and a
 * segment starts at its media-earlier key (its hold and outgoing ease, keyframe.rs `value_at`); a reversed clip plays
 * them backwards, so on the timeline that key is the segment's RIGHT one. The app evaluated every segment from its
 * timeline-left key, which turned holds and one-sided eases round on reversed clips.
 */
class ReverseKeyframeTest {
    /** keyframe.rs `value_at`, straight: keys in media time, the segment from the media-earlier key. */
    private fun engineValueAt(keys: List<Kf>, mt: Long): Double {
        val k = keys.sortedBy { it.mt }
        if (mt <= k.first().mt) return k.first().v[0]
        if (mt >= k.last().mt) return k.last().v[0]
        k.firstOrNull { it.mt == mt }?.let { return it.v[0] }
        val i = k.indexOfLast { it.mt < mt }
        val a = k[i]; val b = k[i + 1]
        if (a.interp == "Hold") return a.v[0]
        val u = (mt - a.mt).toDouble() / (b.mt - a.mt).toDouble()
        return a.v[0] + (b.v[0] - a.v[0]) * ease(a, b, u)
    }

    private fun secs(ticks: Long) = ticks.toDouble() / TICKS_PER_SECOND

    /**
     * A key at media time [mediaSec] as the bridge reports it (lib.rs snapshot): its timeline time mirrored on a
     * reversed clip, its interpolation and influences unchanged.
     */
    private fun key(c: ClipSnap, mediaSec: Double, v: Double, interp: String, inInf: Double = 1.0 / 3, outInf: Double = 1.0 / 3): Kf {
        val mt = secToTicks(mediaSec)
        val sp = kotlin.math.abs(c.speed)
        val t = if (c.reverse) c.start + (c.sourceIn + c.duration * sp - secs(mt)) / sp else c.start + (secs(mt) - c.sourceIn) / sp
        return Kf(mt, t, listOf(v), interp, inInf, outInf)
    }

    private fun clip(reverse: Boolean, speed: Double) = ClipSnap(1, 1, "c", 10.0, 4.0, 1.0, speed, null, reverse = reverse)

    /** The clip with its scale keyed (keys sorted by timeline time, as Engine.kt hands them over). */
    private fun ClipSnap.keyed(keys: List<Kf>) = copy(kf = mapOf(KfKeys.SCALE to keys.sortedBy { it.t }))

    /** Times across the clip, never on a key (keys sit at fractions 0, 0.37 and 1 of the media). */
    private fun times(c: ClipSnap) = (0 until 200).map { c.start + c.duration * (it + 0.5) / 200 }

    private val interps = listOf("Linear", "Hold", "EaseIn", "EaseOut", "Bezier")
    private val influences = listOf(0.1, 1.0 / 3, 0.9)

    /** Every interpolation pair and influence, two and three keys, three speeds: the curve the app shows = the engine's. */
    private fun sweep(reverse: Boolean, check: (ClipSnap, List<Kf>, Double, Double) -> Unit) {
        for (speed in listOf(0.5, 1.0, 2.0)) {
            val c = clip(reverse, speed)
            val m0 = c.sourceIn; val m1 = c.sourceIn + c.duration * speed
            for (ia in interps) for (ib in interps) for (inf in influences) {
                val two = listOf(key(c, m0, 20.0, ia, inf, 1 - inf), key(c, m1, 120.0, ib, 1 - inf, inf))
                val three = listOf(key(c, m0, 20.0, ia, inf, inf), key(c, m0 + 0.37 * (m1 - m0), 150.0, ib, inf, 1 - inf), key(c, m1, 60.0, ia, 1 - inf, inf))
                for (keys in listOf(two, three)) for (t in times(c)) check(c, keys, t, engineValueAt(keys, c.mediaTicksAt(t)))
            }
        }
    }

    @Test fun reversedClipMatchesTheEngine() = sweep(reverse = true) { c, keys, t, want ->
        assertEquals("speed ${c.speed} keys $keys at $t", want, c.keyed(keys).at(t).scale, 1e-3)
    }

    @Test fun forwardClipStillMatchesTheEngine() = sweep(reverse = false) { c, keys, t, want ->
        assertEquals("speed ${c.speed} keys $keys at $t", want, c.keyed(keys).at(t).scale, 1e-3)
    }

    /** The finding's case: media 1 s = 0 (hold), media 5 s = 100; reversed, the engine holds 0 over the whole clip. */
    @Test fun holdOnTheMediaEarlierKey() {
        val c = ClipSnap(1, 1, "c", 0.0, 4.0, 1.0, 1.0, null, reverse = true)
        val keys = listOf(key(c, 1.0, 0.0, "Hold"), key(c, 5.0, 100.0, "Linear"))
        assertEquals(0.0, engineValueAt(keys, c.mediaTicksAt(2.0)), 0.0)
        assertEquals(0.0, c.keyed(keys).at(2.0).scale, 1e-9)
    }

    /** An ease out on the media-earlier key leaves it slowly – on a reversed clip that is the timeline's end of the segment. */
    @Test fun easeOutOnTheMediaEarlierKey() {
        val c = ClipSnap(1, 1, "c", 0.0, 4.0, 1.0, 1.0, null, reverse = true)
        val keys = listOf(key(c, 1.0, 0.0, "EaseOut"), key(c, 5.0, 100.0, "Linear"))
        val want = engineValueAt(keys, c.mediaTicksAt(3.8))
        assertEquals(want, c.keyed(keys).at(3.8).scale, 1e-3)
    }

    private fun Kf.ui() = UiKf(t.toFloat(), mt, interp, v, inInf, outInf)

    /** The clip's volume line and its played level, and the keyframe graph, follow the same rule. */
    @Test fun levelLineAudioAndGraphMatchTheEngine() = sweep(reverse = true) { c, keys, t, want ->
        val ui = keys.sortedBy { it.t }.map { it.ui() }
        assertEquals("graph $keys at $t", want, ui.graphValueAt(t.toFloat(), 0, reversed = true)!!, 1e-3)
        // (the line works in Float seconds: compared a little more loosely)
        assertEquals("line $keys at $t", want, ClipLevel(0f, ui, reversed = true).at(t.toFloat()).toDouble(), 1e-2)
    }

    @Test fun audioPieceOfAReversedClipPlaysTheEngineLevel() {
        val c = ClipSnap(1, 1, "c", 0.0, 4.0, 1.0, 1.0, null, reverse = true)
        val keys = listOf(key(c, 1.0, -30.0, "Hold"), key(c, 5.0, 0.0, "Linear"))
        val piece = AudioPlanner.plan(TrackSnap(1, "A1", false, false, listOf(c.copy(kf = mapOf(KfKeys.LEVEL to keys.sortedBy { it.t })))), { null }).base.single()
        assertTrue(piece.reversed)
        for (t in listOf(0.5, 2.0, 3.5)) assertEquals(engineValueAt(keys, c.mediaTicksAt(t)), piece.levelAt(t), 1e-9)
        assertEquals(-30.0, piece.levelAt(2.0), 1e-9)
    }

    /** A reversed curve of linear keys is the same as before (1 − u is still a straight line). */
    @Test fun linearReversedUnchanged() {
        val c = clip(reverse = true, speed = 1.0)
        val keys = listOf(key(c, 1.0, 10.0, "Linear"), key(c, 2.0, 70.0, "Linear"), key(c, 5.0, 40.0, "Linear")).sortedBy { it.t }
        for (t in times(c)) {
            val a = keys.last { it.t <= t }; val b = keys.first { it.t > t }
            val old = a.v[0] + (b.v[0] - a.v[0]) * (t - a.t) / (b.t - a.t)
            assertEquals(old, c.keyed(keys).at(t).scale, 1e-9)
        }
    }

    /**
     * The lane and the graph on a reversed clip: a hold is drawn on the segment the engine holds, the handles sit on
     * the sides that ease, with the influence of the engine side they stand for, and dragging the handle on a key's
     * right (or picking "ease out" in its menu) eases the curve as it leaves the key along the timeline.
     */
    @Test fun laneAndGraphRolesOnAReversedClip() {
        // timeline order: L (media-later, left) then E (media-earlier, right)
        val l = UiKf(0f, 500, "Linear", listOf(100.0), inInf = 0.7, outInf = 0.2)
        val e = UiKf(4f, 100, "EaseOut", listOf(0.0), inInf = 0.4, outInf = 0.6)
        val ks = listOf(l, e)
        // E's ease out leaves it in media time: along the timeline that is the segment's left end, arriving at E
        assertTrue(sideEases(ks, 1, right = false, reversed = true))
        assertFalse(sideEases(ks, 0, right = true, reversed = true))
        assertEquals(0.6, sideInfluence(e, right = false, reversed = true), 0.0)
        assertEquals(0.7, sideInfluence(l, right = true, reversed = true), 0.0)
        // forward reading is unchanged
        assertTrue(sideEases(ks, 0, right = true, reversed = false).not())
        assertEquals(0.2, sideInfluence(l, right = true, reversed = false), 0.0)
        // E holding: the segment to its left is the hold, and neither handle on it exists
        val held = listOf(l, e.copy(interp = "Hold"))
        assertTrue(holds(held, 0, reversed = true))
        assertFalse(holds(held, 0, reversed = false))
        assertFalse(hasOut(held, 0, reversed = true))
        assertFalse(hasIn(held, 1, reversed = true))
        assertEquals(0.0, held.graphValueAt(2f, 0, reversed = true)!!, 0.0)
        // L holding does nothing on this segment on a reversed clip (it holds the one after it in media time)
        val lHeld = listOf(l.copy(interp = "Hold"), e)
        assertTrue(hasOut(lHeld, 0, reversed = true))
        // dragging L's right handle: its engine in side, eased with the media-previous E as context
        assertFalse(engineOut(right = true, reversed = true))
        val interp = handleEase(mediaPrev(ks, 0, reversed = true)?.interp, l.interp, out = false)
        assertEquals("EaseIn", interp)
        // the menu's "ease out" on a reversed clip stores the same, and shows it as ease out again
        assertEquals(KfEase.IN, KfEase.timeline(KfEase.OUT, reversed = true))
        assertEquals(KfEase.OUT, KfEase.timeline(KfEase.of("EaseIn"), reversed = true))
        assertEquals(KfEase.OUT, KfEase.timeline(KfEase.OUT, reversed = false))
        // … and the curve then leaves L flat along the timeline (linear would be at 97.5 here)
        val eased = listOf(l.copy(interp = interp!!, inInf = 0.5), e.copy(interp = "Linear"))
        assertTrue(100.0 - eased.graphValueAt(0.1f, 0, reversed = true)!! < 1.0)
    }
}
