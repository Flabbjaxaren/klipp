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

    private fun snap(g11: Double = 1.0, t5: Double = 1.0, level11: Double = 0.0): Snapshot {
        val q = base.sequence!!
        val a = q.audio[0]
        val t = a.copy(
            afx = listOf(AfxSnap(0, "tgain", true, mapOf("t" to t5))),
            clips = a.clips.map { c ->
                if (c.id == 11L) c.copy(afx = listOf(AfxSnap(0, "cgain", true, mapOf("g" to g11))), levelDb = level11)
                else c.copy(afx = listOf(AfxSnap(0, "cgain", true, mapOf("g" to 1.0))))
            },
        )
        return base.copy(sequence = q.copy(audio = listOf(t) + q.audio.drop(1)))
    }

    private fun planner(s: Snapshot, @Suppress("UNUSED_PARAMETER") u: (Long) -> Uri?, @Suppress("UNUSED_PARAMETER") m: Float, @Suppress("UNUSED_PARAMETER") c: android.content.Context): ContinuousOrder {
        plans.incrementAndGet()
        val t = s.sequence!!.audio[0]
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

    /** Reads [n] frames from [frame] (waits while the feeder warms up). */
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

    /** The value heard at [frame] by a session opened there (a seek). */
    private fun heardAfterSeek(f: MixFeeder, frame: Long): Float { f.seek(frame); return read(f, frame, 1)[0] }

    private fun near(want: Float, got: Float, what: String) = assertEquals(what, want, got, 1e-6f)

    @Test fun aDragIsHeardInThePlayingSessionInASeeksAndInAClipOpenedLater() {
        val p = preview()
        val e = ready(p, snap())
        val f = e.attach()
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
        } finally { e.detach(f); p.release() }
    }

    /** Paused (nothing read): the drag's steps are kept as its latest value – the next session plays that. */
    @Test fun aDragWhilePausedIsHeardAtTheNextPlay() {
        val p = preview()
        val e = ready(p, snap())
        val f = e.attach()
        try {
            f.seek(0); read(f, 0, 10)
            for (v in listOf(0.9, 0.7, 0.3)) p.liveParam(11, 0, "g", v)
            near(0.03f, heardAfterSeek(f, 2000), "the latest step")
        } finally { e.detach(f); p.release() }
    }

    /** The volume slider (or line): the clip's level dragged; another clip dragged next reverts the first; let go: none. */
    @Test fun aDraggedLevelIsHeardOnItsClipAlone() {
        val p = preview()
        val e = ready(p, snap())
        val f = e.attach()
        try {
            p.liveLevel(11, -6.0206f)
            near(0.05f, heardAfterSeek(f, 1000), "clip 11 dragged −6 dB")
            near(0.1f, heardAfterSeek(f, 4000), "clip 14 isn't")
            p.liveLevel(14, -6.0206f)
            near(0.1f, heardAfterSeek(f, 1000), "clip 11 reverted when another clip is dragged")
            near(0.05f, heardAfterSeek(f, 4000), "clip 14 dragged")
            p.liveLevel(null, null)
            near(0.1f, heardAfterSeek(f, 4000), "let go")
        } finally { e.detach(f); p.release() }
    }

    @Test fun aDragCalledOffGivesThePlansValueBack() {
        val p = preview()
        val e = ready(p, snap(g11 = 0.8))
        val f = e.attach()
        try {
            p.liveParam(11, 0, "g", 0.5)
            near(0.05f, heardAfterSeek(f, 1000), "dragged")
            p.liveParam(11, 0, "g", null)
            near(0.08f, heardAfterSeek(f, 1000), "called off: the plan's value")
        } finally { e.detach(f); p.release() }
    }

    /**
     * Saved while dragged on: the plan holding the saved value commits the saved change only – the newer drag of the
     * same parameter stays an override; and only values changed, so the order keeps its address (no player rebuild).
     */
    @Test fun aSaveCommitsItsChangeANewerDragStaysAndTheAddressIsKept() {
        val p = preview()
        val e = ready(p, snap())
        val uri = e.uri
        val f = e.attach()
        try {
            p.liveParam(11, 0, "g", 0.5)
            p.saving(11, 0, mapOf("g" to 0.5))
            p.liveParam(11, 0, "g", 0.3)      // dragged on while the save is written
            val v = e.version
            val m = p.update(snap(g11 = 0.5), uriOf, "p#1", 1f)
            assertEquals("the order plays on meanwhile, at its address", uri, m?.uri)
            waitFor("the plan swapped in place") { p.update(snap(g11 = 0.5), uriOf, "p#1", 1f); e.version > v }
            assertEquals("no new address", uri, p.update(snap(g11 = 0.5), uriOf, "p#1", 1f)?.uri)
            near(0.03f, heardAfterSeek(f, 1000), "the newer drag stays an override of the new plan")
            p.liveParam(11, 0, "g", null)
            near(0.05f, heardAfterSeek(f, 1000), "called off: the new plan's (saved) value")
        } finally { e.detach(f); p.release() }
    }

    /**
     * A drag saved, then undone (a value changed with no live control): the save was committed – the drag no longer
     * overrides – so the undo's value is heard, in a new session and in the playing one.
     */
    @Test fun afterASaveAnUndoIsHeard() {
        val p = preview()
        val e = ready(p, snap())
        val f = e.attach()
        try {
            p.liveParam(11, 0, "g", 0.5)
            p.saving(11, 0, mapOf("g" to 0.5))
            val v = e.version
            waitFor("the save's plan") { p.update(snap(g11 = 0.5), uriOf, "p#1", 1f); e.version > v }
            near(0.05f, heardAfterSeek(f, 1000), "saved")
            val v2 = e.version
            waitFor("the undo's plan") { p.update(snap(g11 = 1.0), uriOf, "p#1", 1f); e.version > v2 }
            near(0.1f, heardAfterSeek(f, 1000), "undone: a new session")
        } finally { e.detach(f); p.release() }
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
            p.saving(11, 0, mapOf("g" to 0.5))
            val v = e.version
            waitFor("the save's plan") { p.update(snap(g11 = 0.5), uriOf, "p#1", 1f); e.version > v }
            // (an undo of a level and the value at once: a new structure)
            val e2 = ready(p, snap(g11 = 1.0, level11 = -6.0206))
            assertTrue("a new order", e2 !== e)
            val f = e2.attach()
            near(0.05f, heardAfterSeek(f, 1000), "the new plan's value (0.1 × level ½ × g 1)")
            e2.detach(f)
        } finally { p.release() }
    }

    /** A value changed with no drag (undo, a toggle): the playing session gets it – as the old path's chains do. */
    @Test fun aValueChangedWithoutADragReachesThePlayingSession() {
        val p = preview()
        val e = ready(p, snap())
        val f = e.attach()
        try {
            f.seek(0); read(f, 0, 10)
            val v = e.version
            waitFor("the new plan") { p.update(snap(g11 = 0.5), uriOf, "p#1", 1f); e.version > v }
            val played = read(f, 10, 2400)
            near(0.05f, played[(2400 - 1) * 2], "the playing session, later")
            assertEquals("no session opened for it", 1, f.sessionsOpened)
        } finally { e.detach(f); p.release() }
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
            val f1 = e1.attach()
            near(0.05f, heardAfterSeek(f1, 1000), "dragged in its load")
            e1.detach(f1)
            val e2 = ready(p, snap(), "q#1")
            val f2 = e2.attach()
            near(0.1f, heardAfterSeek(f2, 1000), "another project: clip 11 is its own")
            e2.detach(f2)
            val e3 = ready(p, snap(), "p#2")
            val f3 = e3.attach()
            near(0.1f, heardAfterSeek(f3, 1000), "the project loaded again")
            e3.detach(f3)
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
