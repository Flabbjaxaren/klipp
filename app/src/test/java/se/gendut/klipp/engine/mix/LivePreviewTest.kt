package se.gendut.klipp.engine.mix

import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.AfxSnap
import se.gendut.klipp.engine.FxRegistry
import se.gendut.klipp.engine.Snapshot
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger

/**
 * F68 step 6, the live controls in the preview (design 2.6): the app's drags reach the project load's [LiveBus] and its
 * sessions – the playing one, one opened by a seek, a clip's chain opened later; a drag called off gives the plan's
 * value back; a save commits the very change it saved (a newer drag stays), with no new address; a value changed with
 * no drag (undo) reaches the playing session; a session opened from a replaced plan is opened again from the current
 * one; another project load has none of it; the export hears none of it.
 *
 * The planner is the test's: track 5 (clips 11 at 0–3 s and 14 at 3–6 s, 1 kHz, a constant 0.1) with a gain effect
 * per clip (slot 0, "g") and one on the track (slot 0, "t"), their values and the clip's level from the snapshot.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LivePreviewTest {
    private val base = Snapshot.parse(JSONObject(javaClass.classLoader!!.getResource("snapshot_audio.json")!!.readText()))
    private val uriOf: (Long) -> Uri? = { Uri.parse("file:///m/$it.mp4") }
    private val fmt = TrackFormat(1000, 2)
    private val plans = AtomicInteger()
    /** The period the test reads as (an order's feeder belongs to the period attached last). */
    private val me = Any()
    /** A planning the test holds back until it lets it go (the order plannings finish in, set by the test). */
    @Volatile private var gateOf: (Snapshot) -> java.util.concurrent.CountDownLatch? = { null }

    private class Gain(var g: Float, val name: String) : Dsp {
        override fun process(samples: FloatArray, frames: Int) { for (i in 0 until frames * 2) samples[i] *= g }
        override fun setParam(effect: Int, param: String, value: Float): Float? {
            if (effect != 0 || param != name) return null
            val was = g; g = value; return was
        }
    }

    private class Constant : PcmSource {
        override fun read(at: Long, frames: Int, dest: FloatArray) { java.util.Arrays.fill(dest, 0, frames * 2, 0.1f) }
    }

    /** The snapshot with these values; [serial]: its edit serial (the engine's, after the edits it has). */
    private fun snap(g11: Double = 1.0, t5: Double = 1.0, level11: Double = 0.0, serial: Long = 5): Snapshot {
        val q = base.sequence!!
        val a = q.audio[0]
        val t = a.copy(
            afx = listOf(AfxSnap(0, "tgain", true, mapOf("t" to t5))),
            clips = a.clips.map { c ->
                if (c.id == 11L) c.copy(afx = listOf(AfxSnap(0, "cgain", true, mapOf("g" to g11))), levelDb = level11)
                else c.copy(afx = listOf(AfxSnap(0, "cgain", true, mapOf("g" to 1.0))))
            },
        )
        return base.copy(sequence = q.copy(audio = listOf(t) + q.audio.drop(1)), editSerial = serial)
    }

    private fun planner(s: Snapshot, @Suppress("UNUSED_PARAMETER") u: (Long) -> Uri?, @Suppress("UNUSED_PARAMETER") m: Float, @Suppress("UNUSED_PARAMETER") c: android.content.Context): ContinuousOrder {
        plans.incrementAndGet()
        val t = s.sequence!!.audio[0]
        gateOf(s)?.await()
        val voices = t.clips.map { c ->
            val g = c.afx[0].params["g"]!!.toFloat()
            val level = se.gendut.klipp.engine.CompositionBuilder.dbToGain(c.levelDb)
            PlannedVoice(c.id, Math.round(c.start * 1000), Math.round((c.start + c.duration) * 1000), { Constant() }, { level }, { Gain(g, "g") })
        }
        val tg = t.afx[0].params["t"]!!.toFloat()
        return ContinuousOrder.Ready(MixPlan(fmt, 6000, listOf(TrackPlan(t.id, voices, { Gain(tg, "t") }, { 1f })), monoFold = false))
    }

    private fun preview() = ContinuousPreview(ApplicationProvider.getApplicationContext(), { true }, ::planner)

    private fun waitFor(what: String, ms: Long = 5000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (!cond()) { check(System.currentTimeMillis() < end) { "never: $what" }; Thread.sleep(2) }
    }

    /** The preview's ready order for [s] (polled as Playback's update does). */
    private fun ready(p: ContinuousPreview, s: Snapshot, token: String = "p#1"): MixPreview.Entry {
        var e: MixPreview.Entry? = null
        waitFor("a ready order") { val m = p.update(s, uriOf, token, 1f); e = m?.uri?.let { MixPreview.entryOf(it) }; e != null && p.state == "continuous" }
        return e!!
    }

    /** Reads [n] frames from [frame] (waits while the feeder's session opens). */
    private fun read(f: MixFeeder, frame: Long, n: Int): FloatArray {
        val out = FloatArray(n * 2); val buf = FloatArray(256 * 2)
        var got = 0
        val end = System.currentTimeMillis() + 5000
        while (got < n) {
            val k = f.read(frame + got, minOf(256, n - got), buf)
            check(k >= 0) { "the feeder ended: ${f.failed}" }
            if (k == 0) { check(System.currentTimeMillis() < end) { "nothing came" }; Thread.sleep(1); continue }
            System.arraycopy(buf, 0, out, got * 2, k * 2); got += k
        }
        return out
    }

    /** The value heard at [frame] by a session opened there (a start from there). */
    private fun heardAfterSeek(f: MixFeeder, frame: Long): Float { f.seek(frame, MixFeeder.Seek.START); return read(f, frame, 1)[0] }

    private fun near(want: Float, got: Float, what: String) = assertEquals(what, want, got, 1e-6f)

    @Test fun aDragIsHeardInThePlayingSessionInASeeksAndInAClipOpenedLater() {
        val p = preview()
        val e = ready(p, snap())
        val f = e.attach(me)
        try {
            f.seek(0)
            near(0.1f, read(f, 0, 100)[0], "before")
            p.liveParam(11, 0, "g", 0.5)
            // the playing session: after what the ring held ahead (1 s), the dragged value
            val played = read(f, 100, 2400)
            near(0.05f, played[(2400 - 1) * 2], "the playing session, later")
            // a seek: a new session, opened with the override in force
            near(0.05f, heardAfterSeek(f, 1500), "after a seek")
            // the track's chain too, and clip 14 (opened later, at 3 s) has its own value – the track's drag only
            p.liveParam(FxRegistry.trackKey(5), 0, "t", 0.5)
            near(0.025f, heardAfterSeek(f, 500), "clip and track dragged")
            near(0.05f, heardAfterSeek(f, 3500), "clip 14: only the track's drag")
        } finally { e.detach(me); p.release() }
    }

    /** Paused (nothing read): the drag's steps are kept as its latest value – the next session plays that. */
    @Test fun aDragWhilePausedIsHeardAtTheNextPlay() {
        val p = preview()
        val e = ready(p, snap())
        val f = e.attach(me)
        try {
            f.seek(0); read(f, 0, 10)
            for (v in listOf(0.9, 0.7, 0.3)) p.liveParam(11, 0, "g", v)
            near(0.03f, heardAfterSeek(f, 2000), "the latest step")
        } finally { e.detach(me); p.release() }
    }

    /** The volume slider (or line): the clip's level dragged; another clip dragged next reverts the first; let go: none. */
    @Test fun aDraggedLevelIsHeardOnItsClipAlone() {
        val p = preview()
        val e = ready(p, snap())
        val f = e.attach(me)
        try {
            p.liveLevel(11, -6.0206f)
            near(0.05f, heardAfterSeek(f, 1000), "clip 11 dragged −6 dB")
            near(0.1f, heardAfterSeek(f, 4000), "clip 14 isn't")
            p.liveLevel(14, -6.0206f)
            near(0.1f, heardAfterSeek(f, 1000), "clip 11 reverted when another clip is dragged")
            near(0.05f, heardAfterSeek(f, 4000), "clip 14 dragged")
            p.liveLevel(null, null)
            near(0.1f, heardAfterSeek(f, 4000), "let go")
        } finally { e.detach(me); p.release() }
    }

    @Test fun aDragCalledOffGivesThePlansValueBack() {
        val p = preview()
        val e = ready(p, snap(g11 = 0.8))
        val f = e.attach(me)
        try {
            p.liveParam(11, 0, "g", 0.5)
            near(0.05f, heardAfterSeek(f, 1000), "dragged")
            p.liveParam(11, 0, "g", null)
            near(0.08f, heardAfterSeek(f, 1000), "called off: the plan's value")
        } finally { e.detach(me); p.release() }
    }

    /**
     * Saved while dragged on: the plan holding the saved value commits the saved change only – the newer drag of the
     * same parameter stays an override; and only values changed, so the order keeps its address (no player rebuild).
     */
    @Test fun aSaveCommitsItsChangeANewerDragStaysAndTheAddressIsKept() {
        val p = preview()
        val e = ready(p, snap())
        val uri = e.uri
        val f = e.attach(me)
        try {
            p.liveParam(11, 0, "g", 0.5)
            val written = p.saving(11, 0, mapOf("g" to 0.5))
            p.liveParam(11, 0, "g", 0.3)      // dragged on while the save is written
            written(10)
            val v = e.version
            val m = p.update(snap(g11 = 0.5, serial = 10), uriOf, "p#1", 1f)
            assertEquals("the order plays on meanwhile, at its address", uri, m?.uri)
            waitFor("the plan swapped in place") { p.update(snap(g11 = 0.5, serial = 10), uriOf, "p#1", 1f); e.version > v }
            assertEquals("no new address", uri, p.update(snap(g11 = 0.5, serial = 10), uriOf, "p#1", 1f)?.uri)
            near(0.03f, heardAfterSeek(f, 1000), "the newer drag stays an override of the new plan")
            p.liveParam(11, 0, "g", null)
            near(0.05f, heardAfterSeek(f, 1000), "called off: the new plan's (saved) value")
        } finally { e.detach(me); p.release() }
    }

    /**
     * Design 2.3: what makes the next start a new one is a change of what is heard – a drag, an undo – never a save of
     * what is heard already, nor the plan taking it in (a save landing after a pause keeps the session that played).
     */
    @Test fun onlyAChangeOfWhatIsHeardCounts() {
        val p = preview()
        val e = ready(p, snap())
        try {
            val c0 = p.liveChanges
            p.liveParam(11, 0, "g", 0.5)
            val c1 = p.liveChanges
            assertTrue("a drag changes what is heard", c1 > c0)
            val written = p.saving(11, 0, mapOf("g" to 0.5))
            assertEquals("the drag written: the same heard", c1, p.liveChanges)
            written(10)
            val v = e.version
            waitFor("the save's plan") { p.update(snap(g11 = 0.5, serial = 10), uriOf, "p#1", 1f); e.version > v }
            assertEquals("the save seen and its plan in: the same heard", c1, p.liveChanges)
            p.update(snap(g11 = 1.0, serial = 11), uriOf, "p#1", 1f)
            assertTrue("an undo changes what is heard", p.liveChanges > c1)
            val c2 = p.liveChanges
            p.liveLevel(11, 0f)
            assertEquals("a level drag of nothing yet: the same", c2, p.liveChanges)
            p.liveLevel(11, -6f)
            assertTrue("a level dragged", p.liveChanges > c2)
        } finally { p.release() }
    }

    /**
     * Which starts are new ones (design 2.3): any not where the sound paused – however the playhead got there – the end,
     * the first, and one after a sound changed while paused; a pause and play on is not, and the pause's snap to a frame
     * is where the sound paused.
     */
    @Test fun aStartIsANewOneUnlessWhereTheSoundPaused() {
        val m = MixStarts()
        assertTrue("the first start", m.starting(true, 2.0, false, 0))
        m.paused(5.013, 0); m.settled(5.0)
        assertTrue("a pause and play on: not new", !m.starting(true, 5.0, false, 0))
        m.paused(5.0, 0)
        assertTrue("from another place (a scrub, a stretch's start snapped to on play)", m.starting(true, 3.0, false, 0))
        m.paused(3.4, 0)
        assertTrue("the playhead's float rounding is the same place", !m.starting(true, 3.4f.toDouble(), false, 0))
        m.paused(3.4, 0)
        assertTrue("a sound changed while paused", m.starting(true, 3.4, false, 1))
        m.paused(3.4, 1)
        assertTrue("from the end", m.starting(true, 3.4, true, 1))
        assertTrue("two starts with no pause between: the second is new", m.starting(true, 3.4, false, 1))
        m.paused(3.4, 1)
        assertTrue("no continuous mix: never new", !m.starting(false, 9.0, false, 1))
    }

    /**
     * A drag saved, then undone (a value changed with no live control): the save was committed – the drag no longer
     * overrides – so the undo's value is heard, in a new session and in the playing one.
     */
    @Test fun afterASaveAnUndoIsHeard() {
        val p = preview()
        val e = ready(p, snap())
        val f = e.attach(me)
        try {
            p.liveParam(11, 0, "g", 0.5)
            p.saving(11, 0, mapOf("g" to 0.5))(10)
            val v = e.version
            waitFor("the save's plan") { p.update(snap(g11 = 0.5, serial = 10), uriOf, "p#1", 1f); e.version > v }
            near(0.05f, heardAfterSeek(f, 1000), "saved")
            val v2 = e.version
            waitFor("the undo's plan") { p.update(snap(g11 = 1.0, serial = 10), uriOf, "p#1", 1f); e.version > v2 }
            near(0.1f, heardAfterSeek(f, 1000), "undone: a new session")
        } finally { e.detach(me); p.release() }
    }

    /**
     * A saved drag doesn't outlive its save: the save committed, a later change of structure (a level, here, with the
     * value undone too) is a new order whose sessions play its plan – no override of the drag is left to give them.
     */
    @Test fun aSavedDragDoesntOutliveItsSave() {
        val p = preview()
        val e = ready(p, snap())
        try {
            p.liveParam(11, 0, "g", 0.5)
            p.saving(11, 0, mapOf("g" to 0.5))(10)
            val v = e.version
            waitFor("the save's plan") { p.update(snap(g11 = 0.5, serial = 10), uriOf, "p#1", 1f); e.version > v }
            // (an undo of a level and the value at once: a new structure)
            val e2 = ready(p, snap(g11 = 1.0, level11 = -6.0206, serial = 10))
            assertTrue("a new order", e2 !== e)
            val f = e2.attach(me)
            near(0.05f, heardAfterSeek(f, 1000), "the new plan's value (0.1 × level ½ × g 1)")
            e2.detach(me)
        } finally { p.release() }
    }

    /** Reads on from [from] in blocks of 50 frames until [want] is heard (the playing session: no seek); the frame after. */
    private fun playUntil(f: MixFeeder, from: Long, want: Float, what: String, within: Int = 1500): Long {
        var at = from
        while (at < from + within) {
            val b = read(f, at, 50); at += 50
            if (kotlin.math.abs(b[(50 - 1) * 2] - want) < 1e-6f) return at
        }
        throw AssertionError("$what: $want not heard within $within frames (last ${read(f, at, 1)[0]})")
    }

    /**
     * A1: the playing session's revert base follows a saved plan. A → drag B → save B (its plan swapped in) → drag C →
     * called off: the same session goes back to B (the saved value), not to A (its own plan's) – no seek, no new session.
     * (The track's chain: it plays the whole timeline – at the test's 1 kHz a change waits for the core's 1024-frame
     * block, so three changes take longer than one clip.)
     */
    @Test fun aDragAfterASaveCalledOffGoesBackToTheSavedValueInTheSameSession() {
        val p = preview()
        val e = ready(p, snap())
        val f = e.attach(me)
        val track = FxRegistry.trackKey(5)
        try {
            f.seek(0)
            var at = playUntil(f, 0, 0.1f, "A")
            p.liveParam(track, 0, "t", 0.5)
            at = playUntil(f, at, 0.05f, "dragged to B")
            p.saving(track, 0, mapOf("t" to 0.5))(10)
            val v = e.version
            waitFor("B's plan swapped in") { p.update(snap(t5 = 0.5, serial = 10), uriOf, "p#1", 1f); e.version > v }
            at = playUntil(f, at, 0.05f, "B saved")
            p.liveParam(track, 0, "t", 0.3)
            at = playUntil(f, at, 0.03f, "dragged to C")
            p.liveParam(track, 0, "t", null)
            at = playUntil(f, at, 0.05f, "called off: back to B")
            assertTrue("within the timeline: $at", at < 6000)
            assertEquals("one session all along", 1, f.sessionsOpened)
        } finally { e.detach(me); p.release() }
    }

    /**
     * A2: a save undone before its plan came. The save's planning is held back; the undo's snapshot is the ready order's
     * audio again: the drag is settled at once – A in the playing session and after a seek – and the save's planning,
     * let go after, is dropped.
     */
    @Test fun aSaveUndoneBeforeItsPlanCameEndsTheDrag() {
        val p = preview()
        val e = ready(p, snap())
        val f = e.attach(me)
        val gate = java.util.concurrent.CountDownLatch(1)
        gateOf = { s -> gate.takeIf { s.sequence!!.audio[0].clips.first { it.id == 11L }.afx[0].params["g"] == 0.5 } }
        try {
            f.seek(0)
            var at = playUntil(f, 0, 0.1f, "A")
            p.liveParam(11, 0, "g", 0.5)
            at = playUntil(f, at, 0.05f, "dragged to B")
            val written = p.saving(11, 0, mapOf("g" to 0.5))
            written(10)
            val v = e.version
            p.update(snap(g11 = 0.5, serial = 10), uriOf, "p#1", 1f)       // the save's snapshot: its planning held
            waitFor("B's planning started") { plans.get() >= 2 }
            p.update(snap(g11 = 1.0, serial = 10), uriOf, "p#1", 1f)       // undone before B's plan came
            at = playUntil(f, at, 0.1f, "the playing session: A again")
            assertEquals("settled", 0, p.pendingWrites)
            gate.countDown()
            Thread.sleep(200)
            p.update(snap(g11 = 1.0, serial = 10), uriOf, "p#1", 1f)
            assertEquals("B's planning dropped", v, e.version)
            playUntil(f, at, 0.1f, "still A")
            near(0.1f, heardAfterSeek(f, 2000), "a seek: A")
            assertEquals(1 + 1, f.sessionsOpened)
        } finally { gate.countDown(); e.detach(me); p.release() }
    }

    /**
     * A newer drag called off while a save waits for its plan (the plan held back): the playing session goes back to the
     * saved drag (B), not to the plan before it (A) – then the save's plan settles it, B as the plan's value.
     */
    @Test fun aDragCalledOffWhileASaveWaitsForItsPlanGoesBackToTheSavedDrag() {
        val p = preview()
        val e = ready(p, snap())
        val f = e.attach(me)
        val track = FxRegistry.trackKey(5)
        val gate = java.util.concurrent.CountDownLatch(1)
        gateOf = { s -> gate.takeIf { s.sequence!!.audio[0].afx[0].params["t"] == 0.5 } }
        try {
            f.seek(0)
            var at = playUntil(f, 0, 0.1f, "A")
            p.liveParam(track, 0, "t", 0.5)
            at = playUntil(f, at, 0.05f, "dragged to B")
            p.saving(track, 0, mapOf("t" to 0.5))(10)
            val v = e.version
            p.update(snap(t5 = 0.5, serial = 10), uriOf, "p#1", 1f)        // B's planning: held
            waitFor("B's planning started") { plans.get() >= 2 }
            p.liveParam(track, 0, "t", 0.3)
            at = playUntil(f, at, 0.03f, "dragged to C")
            p.liveParam(track, 0, "t", null)
            at = playUntil(f, at, 0.05f, "called off: back to the saved B, not A")
            // (the save is seen already: B is the snapshot's value, which the plan doesn't hold yet)
            gate.countDown()
            waitFor("B's plan swapped in") { p.update(snap(t5 = 0.5, serial = 10), uriOf, "p#1", 1f); e.version > v }
            assertEquals("settled", 0, p.pendingWrites)
            at = playUntil(f, at, 0.05f, "B, the plan's")
            assertTrue("within the timeline: $at", at < 6000)
            assertEquals("one session all along", 1, f.sessionsOpened)
            near(0.05f, heardAfterSeek(f, 500), "a seek: B")
        } finally { gate.countDown(); e.detach(me); p.release() }
    }

    /**
     * A4: two writes of one target, the later one fails, while the earlier one's plan is still being made (held). The
     * engine has the earlier write's value (B): that is what is heard – not the plan before it (A) – in the playing session
     * and after a seek, and still once B's plan is in.
     */
    @Test fun aFailedLaterWriteLeavesTheEarlierWritesValue() {
        val p = preview()
        val e = ready(p, snap())
        val f = e.attach(me)
        val track = FxRegistry.trackKey(5)
        val gate = java.util.concurrent.CountDownLatch(1)
        gateOf = { s -> gate.takeIf { s.sequence!!.audio[0].afx[0].params["t"] == 0.5 } }
        try {
            f.seek(0)
            var at = playUntil(f, 0, 0.1f, "A")
            p.liveParam(track, 0, "t", 0.5)
            at = playUntil(f, at, 0.05f, "dragged to B")
            p.saving(track, 0, mapOf("t" to 0.5))(10)                              // B written
            val v = e.version
            p.update(snap(t5 = 0.5, serial = 10), uriOf, "p#1", 1f)            // B's planning: held
            waitFor("B's planning started") { plans.get() >= 2 }
            p.liveParam(track, 0, "t", 0.3)
            at = playUntil(f, at, 0.03f, "dragged to C")
            p.saving(track, 0, mapOf("t" to 0.3))(-1)                              // C's write failed: the engine has B
            at = playUntil(f, at, 0.05f, "the engine's B, not the plan before it")
            near(0.05f, heardAfterSeek(f, 4000), "a seek: B")
            gate.countDown()
            waitFor("B's plan swapped in") { p.update(snap(t5 = 0.5, serial = 10), uriOf, "p#1", 1f); e.version > v }
            playUntil(f, 4001, 0.05f, "B, the plan's")
        } finally { gate.countDown(); e.detach(me); p.release() }
    }

    /** A save that wrote nothing (the write failed, or changed nothing: −1): the drag ends at the plan's value. */
    @Test fun aSaveThatWroteNothingEndsTheDrag() {
        val p = preview()
        val e = ready(p, snap())
        val f = e.attach(me)
        try {
            p.liveParam(11, 0, "g", 0.5)
            near(0.05f, heardAfterSeek(f, 1000), "dragged")
            p.saving(11, 0, mapOf("g" to 0.5))(-1)
            assertEquals("nothing waits", 0, p.pendingWrites)
            near(0.1f, heardAfterSeek(f, 1000), "the plan's value: what the engine has")
        } finally { e.detach(me); p.release() }
    }

    /**
     * A3: a save is settled by its write (the snapshot serial it made), not by a value. A plan from before the write
     * doesn't settle it even holding the same value; the plan from the write settles it even when the engine kept another
     * value than the one written (rounded or clamped) – that value is then heard.
     */
    @Test fun aSaveIsSettledByItsWriteNotByItsValue() {
        val p = preview()
        val e = ready(p, snap())
        val f = e.attach(me)
        try {
            p.liveParam(11, 0, "g", 0.5)
            val written = p.saving(11, 0, mapOf("g" to 0.5))
            var v = e.version
            waitFor("a plan from before the write, with the same value") { p.update(snap(g11 = 0.5, serial = 9), uriOf, "p#1", 1f); e.version > v }
            assertEquals("not settled by it", 1, p.pendingWrites)
            written(10)
            v = e.version
            waitFor("the write's plan (the engine kept 0.6)") { p.update(snap(g11 = 0.6, serial = 10), uriOf, "p#1", 1f); e.version > v }
            assertEquals("settled", 0, p.pendingWrites)
            near(0.06f, heardAfterSeek(f, 1000), "the engine's value, not the drag's")
        } finally { e.detach(me); p.release() }
    }

    /**
     * A3: quick saves A → B → A. The first save's plan comes after the second save was made: it doesn't settle the
     * second (written later) – the drag back to A stays and is heard; the second's plan settles it.
     */
    @Test fun quickSavesSettleInTheOrderOfTheirWrites() {
        val p = preview()
        val e = ready(p, snap())
        val f = e.attach(me)
        try {
            p.liveParam(11, 0, "g", 0.5)
            val w1 = p.saving(11, 0, mapOf("g" to 0.5))
            p.liveParam(11, 0, "g", 1.0)
            val w2 = p.saving(11, 0, mapOf("g" to 1.0))
            w1(10); w2(11)
            var v = e.version
            waitFor("B's plan") { p.update(snap(g11 = 0.5, serial = 10), uriOf, "p#1", 1f); e.version > v }
            assertEquals("the second save waits", 1, p.pendingWrites)
            near(0.1f, heardAfterSeek(f, 1000), "the drag back to A stays over B's plan")
            v = e.version
            waitFor("A's plan") { p.update(snap(g11 = 1.0, serial = 11), uriOf, "p#1", 1f); e.version > v }
            assertEquals("settled", 0, p.pendingWrites)
            near(0.1f, heardAfterSeek(f, 1000), "A")
            p.liveParam(11, 0, "g", null)
            near(0.1f, heardAfterSeek(f, 1000), "no drag left to call off")
        } finally { e.detach(me); p.release() }
    }

    /** A value changed with no drag for a clip not open yet: the playing session opens it later from the new value. */
    @Test fun aClipOpenedLaterInThePlayingSessionStartsFromTheNewValue() {
        val p = preview()
        val e = ready(p, snap())
        val f = e.attach(me)
        try {
            f.seek(0); read(f, 0, 10)
            val v = e.version
            // (clip 14's value changed, 1.0 → 0.4, with no drag – clip 14 isn't open yet)
            waitFor("the new plan") { p.update(snap(g11 = 1.0, serial = 6).let { s -> s.copy(sequence = s.sequence!!.copy(audio = s.sequence!!.audio.map { t -> t.copy(clips = t.clips.map { c -> if (c.id == 14L) c.copy(afx = listOf(AfxSnap(0, "cgain", true, mapOf("g" to 0.4)))) else c }) })) }, uriOf, "p#1", 1f); e.version > v }
            val played = read(f, 10, 3500)
            near(0.04f, played[(3500 - 1) * 2], "clip 14, opened at 3 s in the same session")
            assertEquals("no session opened for it", 1, f.sessionsOpened)
        } finally { e.detach(me); p.release() }
    }

    /**
     * The rule, systematically: seeded random sequences of drags, call-offs, saves, writes done or failed (in the order
     * they were made, as the engine's lock makes them), snapshots, undos, plannings held back and let go, and project
     * loads. After every step the playing session (no seek) and a session opened by a seek hear what the rule says: the
     * drag; else the latest write not seen yet (in flight, or done after the latest snapshot); else the latest snapshot's
     * value – whatever plan is published meanwhile.
     */
    @Test fun theRuleHoldsOverRandomSequences() {
        MixPreview.blockFrames = 16
        try { for (seed in 1L..12L) ruleRun(seed, 45) } finally { MixPreview.blockFrames = 1024 }
    }

    private fun ruleRun(seed: Long, steps: Int) {
        val rnd = java.util.Random(seed)
        val track = FxRegistry.trackKey(5)
        val p = preview()
        var load = 1
        var token = "r$seed#$load"
        // the engine (its value and edit serial; the undo steps) and what the preview was shown
        var engine = 1.0; var serial = 5L; val undo = ArrayList<Double>()
        var seenValue = 1.0; var seenSerial = 5L
        // the model's books
        var drag: Double? = null
        class W(val value: Double, val cb: (Long) -> Unit) { var serial: Long? = null; var failed = false }
        val writes = ArrayList<W>()
        var gate: java.util.concurrent.CountDownLatch? = null
        gateOf = { gate }
        fun expected(): Double {
            drag?.let { return it }
            val w = writes.filter { !it.failed && (it.serial == null || it.serial!! > seenSerial) }
                .maxWithOrNull(compareBy<W>({ it.serial ?: Long.MAX_VALUE }, { writes.indexOf(it) }))
            return w?.value ?: seenValue
        }
        fun show() { seenValue = engine; seenSerial = serial; p.update(snap(t5 = engine, serial = serial), uriOf, token, 1f) }
        var e = ready(p, snap(t5 = engine, serial = serial), token)
        var f = e.attach(me); f.seek(0)
        var at = 0L
        val log = ArrayList<String>()
        try {
            for (step in 0 until steps) {
                val inFlight = writes.filter { it.serial == null && !it.failed }
                val ev = rnd.nextInt(10)
                when {
                    ev <= 1 -> { val v = (2 + rnd.nextInt(7)) / 10.0; drag = v; p.liveParam(track, 0, "t", v); log += "drag $v" }
                    ev == 2 && drag != null -> { drag = null; p.liveParam(track, 0, "t", null); log += "call off" }
                    ev == 3 && drag != null -> { val v = drag!!; drag = null; writes += W(v, p.saving(track, 0, mapOf("t" to v))); log += "save $v" }
                    ev == 4 && inFlight.isNotEmpty() -> {
                        val w = inFlight.first()
                        if (rnd.nextInt(4) == 0) { w.failed = true; w.cb(-1); log += "write ${w.value} failed" }
                        else { undo += engine; engine = w.value; serial++; w.serial = serial; w.cb(serial); log += "write ${w.value} done ($serial)" }
                    }
                    ev == 5 -> { show(); log += "snapshot $engine ($serial)" }
                    ev == 6 && undo.isNotEmpty() && inFlight.isEmpty() -> { engine = undo.removeAt(undo.size - 1); log += "undo → $engine"; show() }
                    ev == 7 -> {
                        if (gate == null) { gate = java.util.concurrent.CountDownLatch(1); log += "hold plannings" }
                        else { gate!!.countDown(); gate = null; log += "let plannings go" }
                    }
                    ev == 8 && rnd.nextInt(3) == 0 && inFlight.isEmpty() -> {
                        // another project and this one again: a new load – no drag, no write of the old one
                        gate?.countDown(); gate = null
                        e.detach(me)
                        p.update(snap(), uriOf, "other#$seed", 1f)
                        load++; token = "r$seed#$load"; drag = null; writes.clear()
                        seenValue = engine; seenSerial = serial
                        e = ready(p, snap(t5 = engine, serial = serial), token)
                        f = e.attach(me); f.seek(0); at = 0
                        log += "project left and loaded again"
                    }
                    else -> continue
                }
                val want = (expected() * 0.1).toFloat()
                if (at > 5000) { f.seek(0); at = 0 }
                try {
                    at = playUntil(f, at, want, "seed $seed step $step", within = 900)
                    if (step % 4 == 0) { val k = 500L + rnd.nextInt(4000); near(want, heardAfterSeek(f, k), "seed $seed step $step, a seek"); at = k + 1 }
                } catch (x: AssertionError) {
                    throw AssertionError("${x.message}\n  after: ${log.takeLast(12).joinToString(" | ")}", x)
                }
            }
        } finally { gate?.countDown(); gateOf = { null }; e.detach(me); p.release() }
    }

    /**
     * A clip's level saved from the slider is the change from its saved level at the playhead (a keyframe's there, not
     * the clip's own level): held as the level it makes on the clip's own (−6 dB here: the drag and the save +2 dB).
     */
    @Test fun aLevelSavedIsTheChangeTheSliderMade() {
        val p = preview()
        val e = ready(p, snap(level11 = -6.0))
        val f = e.attach(me)
        try {
            near(0.0501f, heardAfterSeek(f, 1000).let { Math.round(it * 10000) / 10000f }, "−6 dB")
            p.liveLevel(11, 2f)
            near(0.0631f, heardAfterSeek(f, 1000).let { Math.round(it * 10000) / 10000f }, "dragged +2 dB")
            p.levelSaving(11, 2f)            // let go: written, +2 dB from the saved level at the playhead
            near(0.0631f, heardAfterSeek(f, 1000).let { Math.round(it * 10000) / 10000f }, "while the write waits: still +2 dB")
        } finally { e.detach(me); p.release() }
    }

    /** A write made in a load left meanwhile (another project opened): its result is that load's – nothing here. */
    @Test fun aWriteOfALoadLeftIsIgnored() {
        val p = preview()
        try {
            ready(p, snap(), "p#1")
            p.liveParam(11, 0, "g", 0.5)
            val w = p.saving(11, 0, mapOf("g" to 0.5))
            val e2 = ready(p, snap(), "p#2")
            w(10)
            assertEquals(0, p.pendingWrites)
            val f = e2.attach(me)
            near(0.1f, heardAfterSeek(f, 1000), "the new load: its plan's value")
            e2.detach(me)
        } finally { p.release() }
    }

    /** A value changed with no drag (undo, a toggle): the playing session gets it – as the old path's chains do. */
    @Test fun aValueChangedWithoutADragReachesThePlayingSession() {
        val p = preview()
        val e = ready(p, snap())
        val f = e.attach(me)
        try {
            f.seek(0); read(f, 0, 10)
            val v = e.version
            waitFor("the new plan") { p.update(snap(g11 = 0.5), uriOf, "p#1", 1f); e.version > v }
            val played = read(f, 10, 2400)
            near(0.05f, played[(2400 - 1) * 2], "the playing session, later")
            assertEquals("no session opened for it", 1, f.sessionsOpened)
        } finally { e.detach(me); p.release() }
    }

    /**
     * A session whose plan was read before a swap and opened after it: refused (the live controls are at the new plan)
     * and opened again from the current one – never from the old plan.
     */
    @Test fun aSessionOpenedFromAReplacedPlanIsOpenedAgainFromTheCurrent() {
        val bus = LiveBus("p#9")
        val old = MixPlan(fmt, 6000, listOf(TrackPlan(5, listOf(PlannedVoice(11, 0, 6000, { Constant() }, { 1f }, { Gain(1f, "g") })), null, { 1f })), monoFold = false, version = 0)
        val new = MixPlan(fmt, 6000, listOf(TrackPlan(5, listOf(PlannedVoice(11, 0, 6000, { Constant() }, { 1f }, { Gain(0.5f, "g") })), null, { 1f })), monoFold = false, version = 1)
        bus.commit(1, emptyMap())
        var reads = 0
        // (the first read is from before the swap: the old plan)
        val f = MixFeeder(old, bus, current = { if (reads++ == 0) old else new })
        try {
            near(0.05f, heardAfterSeek(f, 500), "opened again from the current plan")
            assertEquals(1, f.staleReopened)
        } finally { f.close() }
    }

    /** Another project load (another project opened, or the same one again): no drag of the one before. */
    @Test fun anotherProjectLoadHasNoneOfTheDrags() {
        val p = preview()
        try {
            val e1 = ready(p, snap(), "p#1")
            p.liveParam(11, 0, "g", 0.5)
            val f1 = e1.attach(me)
            near(0.05f, heardAfterSeek(f1, 1000), "dragged in its load")
            e1.detach(me)
            val e2 = ready(p, snap(), "q#1")
            val f2 = e2.attach(me)
            near(0.1f, heardAfterSeek(f2, 1000), "another project: clip 11 is its own")
            e2.detach(me)
            val e3 = ready(p, snap(), "p#2")
            val f3 = e3.attach(me)
            near(0.1f, heardAfterSeek(f3, 1000), "the project loaded again")
            e3.detach(me)
            assertTrue("the first load's mix stopped", e1.isClosed)
        } finally { p.release() }
    }

    /** The export renders the frozen order: a drag in the preview's live controls isn't in it. */
    @Test fun theExportHearsNoDrag(): Unit = runBlocking {
        val p = preview()
        val dir = File(System.getProperty("java.io.tmpdir"), "f68live_${System.nanoTime()}")
        try {
            ready(p, snap())
            p.liveParam(11, 0, "g", 0.5)
            p.liveParam(FxRegistry.trackKey(5), 0, "t", 0.5)
            val mix = ContinuousExport.renderPlanned(dir, 1000, {}, {}) { planner(snap(), uriOf, 1f, ApplicationProvider.getApplicationContext()) }!!
            val bytes = mix.file!!.readBytes()
            val fb = ByteBuffer.wrap(bytes, 44, bytes.size - 44).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
            near(0.1f, fb.get(1000 * 2), "clip 11 in the export")
            mix.file!!.delete()
            Unit
        } finally { p.release(); dir.deleteRecursively() }
    }
}
