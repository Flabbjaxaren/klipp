package se.gendut.klipp.engine.mix

import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.Snapshot

/**
 * F68 step 6: what the preview plays when its order can't be had. A project the core can't play is a decision made
 * before (the old path, said); a planning that fails is a failure – said, no sound, never the old path instead.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ContinuousPreviewTest {
    /** This test's own project load (an order of another test's load, left in the registry, never meets it). */
    private val load = "cp${System.nanoTime()}#1"
    private val s = Snapshot.parse(JSONObject(javaClass.classLoader!!.getResource("snapshot_audio.json")!!.readText()))
    private val uriOf: (Long) -> Uri? = { Uri.parse("file:///m/$it.mp4") }

    private fun settled(p: ContinuousPreview): ContinuousExport.Mix? {
        val end = System.currentTimeMillis() + 5000
        p.update(s, uriOf, load, 1f)
        while (p.state == "preparing") {
            check(System.currentTimeMillis() < end) { "never planned" }
            Thread.sleep(5)
        }
        // The worker can publish its result between update returning null and
        // the state check. Read the mix only after observing completion.
        return p.update(s, uriOf, load, 1f)
    }

    private fun preview(planner: (Snapshot, (Long) -> Uri?, Float, android.content.Context) -> ContinuousOrder) =
        ContinuousPreview(ApplicationProvider.getApplicationContext(), { true }, planner)

    @Test fun anEmptyMixDoesNotForceAPlaybackRestart() {
        val plan = MixPlan(TrackFormat(48000, 2), 144000, emptyList())
        val p = preview { _, _, _, _ -> ContinuousOrder.Ready(plan) }
        try {
            val result = checkNotNull(settled(p))
            assertNull(result.uri)
            assertTrue(!p.active)
        } finally { p.release() }
    }

    @Test fun aPlanningThatFailsIsAFailureNotTheOldPath() {
        val p = preview { _, _, _, _ -> throw IllegalStateException("a bug") }
        try {
            val m = settled(p)
            assertTrue("state: ${p.state}", p.state.startsWith("failed: IllegalStateException: a bug"))
            assertTrue("no sound, not the old path (null would play the old pieces)", m != null && m.uri == null)
        } finally { p.release() }
    }

    /** The alpha.14 review's B06: "Try again" after a failed planning plans anew (here: the second time it is refused). */
    @Test fun tryingAgainAfterAFailurePlansAnew() {
        var calls = 0
        val p = preview { _, _, _, _ -> if (++calls == 1) throw IllegalStateException("a bug") else ContinuousOrder.Unsupported("second time") }
        try {
            settled(p)
            assertTrue(p.state, p.state.startsWith("failed"))
            // (asked again without retry: the failure stands – nothing is planned again on its own)
            p.update(s, uriOf, load, 1f); Thread.sleep(50)
            assertEquals(1, calls)
            val rev = ContinuousPreview.revision
            p.retry()
            assertEquals("the player is rebuilt", rev + 1, ContinuousPreview.revision)
            assertNull(settled(p))
            assertEquals(2, calls)
            assertEquals("old path: second time", p.state)
        } finally { p.release() }
    }

    @Test fun aProjectTheCoreCantPlayIsTheOldPathSaid() {
        val p = preview { _, _, _, _ -> ContinuousOrder.Unsupported("denoise as a track insert") }
        try {
            assertNull("the old path", settled(p))
            assertEquals("old path: denoise as a track insert", p.state)
        } finally { p.release() }
    }

    @Test fun aReversedFileBeingMadeIsTheOldPathUntilReady() {
        val p = preview { _, _, _, _ -> throw PreparedSoundMissing("clip 14: its reversed sound isn't ready") }
        try {
            assertNull(settled(p))
            assertTrue(p.state, p.state.startsWith("old path: clip 14") && p.state.endsWith("(yet)"))
        } finally { p.release() }
    }

    /**
     * C1: the sound failing while it plays (a decoder or an effect throwing in the feeder) is said – "failed" with its
     * reason – not "continuous"; a fresh feeder that plays (a rebuilt composition) says continuous again; another project
     * load starts without the failure.
     */
    @Test fun aFailureWhilePlayingIsSaidAndDoesntOutliveItsMix() {
        val fails = java.util.concurrent.atomic.AtomicInteger(1)
        val src = object : PcmSource {
            override fun read(at: Long, frames: Int, dest: FloatArray) {
                if (at >= 300 && fails.getAndDecrement() > 0) error("decoder died")
                java.util.Arrays.fill(dest, 0, frames * 2, 0.1f)
            }
        }
        val plan = MixPlan(TrackFormat(1000, 2), 3000, listOf(TrackPlan(5, listOf(PlannedVoice(11, 0, 3000, { src })), null, { 1f })))
        val p = preview { _, _, _, _ -> ContinuousOrder.Ready(plan) }
        try {
            val m = settled(p)!!
            assertEquals("continuous", p.state)
            val e = MixPreview.entryOf(m.uri!!)!!
            val me = Any()
            val f = e.attach(me)
            f.seek(0)
            val buf = FloatArray(512)
            var at = 0L
            val end = System.currentTimeMillis() + 5000
            while (f.failed == null && System.currentTimeMillis() < end) { val n = f.read(at, 256, buf); if (n > 0) at += n else Thread.sleep(2) }
            val endS = System.currentTimeMillis() + 2000
            while (!p.state.startsWith("failed") && System.currentTimeMillis() < endS) Thread.sleep(2)
            assertTrue("said: ${p.state}", p.state.startsWith("failed: IllegalStateException: decoder died"))
            // a rebuilt composition: a fresh feeder that plays – continuous again
            val me2 = Any()
            val f2 = e.attach(me2)
            f2.seek(0)
            val endR = System.currentTimeMillis() + 5000
            while (f2.read(0, 256, buf) <= 0 && System.currentTimeMillis() < endR) Thread.sleep(2)
            val endC = System.currentTimeMillis() + 2000
            while (p.state != "continuous" && System.currentTimeMillis() < endC) Thread.sleep(2)
            assertEquals("the retry plays", "continuous", p.state)
            e.detach(me2); e.detach(me)
            // and another project load starts afresh
            fails.set(1)
            p.update(s, uriOf, "p#2", 1f)
            val endP = System.currentTimeMillis() + 5000
            while (p.state != "continuous" && System.currentTimeMillis() < endP) { Thread.sleep(5); p.update(s, uriOf, "p#2", 1f) }
            assertEquals("continuous", p.state)
        } finally { p.release() }
    }

    private fun failingOnce(fails: java.util.concurrent.atomic.AtomicInteger) = object : PcmSource {
        override fun read(at: Long, frames: Int, dest: FloatArray) {
            if (at >= 300 && fails.getAndDecrement() > 0) error("decoder died")
            java.util.Arrays.fill(dest, 0, frames * 2, 0.1f)
        }
    }

    private fun failFeeder(f: MixFeeder) {
        f.seek(0)
        val buf = FloatArray(512); var at = 0L
        val end = System.currentTimeMillis() + 5000
        while (f.failed == null && System.currentTimeMillis() < end) { val n = f.read(at, 256, buf); if (n > 0) at += n else Thread.sleep(2) }
        check(f.failed != null)
    }

    /**
     * C1, the lock order: an order's listener is never called under the order's lock – neither for a fresh feeder (from
     * attach) nor for a failure (from the feeder's thread). The listener takes the preview's lock; a plan's publishing
     * takes the preview's lock and then the order's: called under the order's, the two made a cycle.
     */
    @Test fun anOrdersListenerIsNeverCalledUnderTheOrdersLock() {
        val fails = java.util.concurrent.atomic.AtomicInteger(1)
        val e = MixPreview.prepared("c1#lock", 1, MixPlan(TrackFormat(1000, 2), 3000, listOf(TrackPlan(5, listOf(PlannedVoice(11, 0, 3000, { failingOnce(fails) })), null, { 1f }))), null)
        val held = java.util.Collections.synchronizedList(ArrayList<Boolean>())
        val got = java.util.concurrent.CountDownLatch(3)
        val failureSaid = java.util.concurrent.CountDownLatch(1)
        e.onFailure = { _, err -> held += Thread.holdsLock(e); got.countDown(); if (err != null) failureSaid.countDown() }
        try {
            val f = e.attach(Any())          // a fresh feeder: said
            failFeeder(f)                    // its failure: said from its thread
            // (f.failed is set before the listener is told: a feeder replaced in between rightly says nothing, so the
            // failure is let be said before the next attach)
            assertTrue("the failure is said", failureSaid.await(3, java.util.concurrent.TimeUnit.SECONDS))
            e.attach(Any())                  // the failed one replaced: said
            assertTrue(got.await(3, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals("never under the order's lock", listOf(false, false, false), held.toList())
        } finally { MixPreview.leave("c1#lock") }
    }

    /**
     * C1, the race: a failure of a feeder replaced meanwhile, said after the retry's fresh feeder (the order of delivery
     * held and set by the test), doesn't overwrite the state – the generation is checked where the state is set.
     */
    @Test fun aReplacedFeedersLateFailureDoesntOverwriteTheRetry() {
        val fails = java.util.concurrent.atomic.AtomicInteger(1)
        val plan = MixPlan(TrackFormat(1000, 2), 3000, listOf(TrackPlan(5, listOf(PlannedVoice(11, 0, 3000, { failingOnce(fails) })), null, { 1f })))
        val p = preview { _, _, _, _ -> ContinuousOrder.Ready(plan) }
        val held = java.util.Collections.synchronizedList(ArrayList<() -> Unit>())
        try {
            val m = settled(p)!!
            val e = MixPreview.entryOf(m.uri!!)!!
            MixPreview.deliver = { held += it }
            val f1 = e.attach(Any())
            failFeeder(f1)                   // its failure: held back
            // (f1.failed is set before the failure is said: a feeder replaced in between rightly says nothing, so both
            // are waited for before the retry)
            val end = System.currentTimeMillis() + 2000
            while (held.size < 2 && System.currentTimeMillis() < end) Thread.sleep(2)
            assertEquals("fresh, then failed", 2, held.size)
            e.attach(Any())                  // the retry: a fresh feeder, said – held back too
            while (held.size < 3 && System.currentTimeMillis() < end) Thread.sleep(2)
            assertEquals("fresh, failed, fresh again", 3, held.size)
            held[0](); held[2]()             // the first feeder, then the retry: continuous
            assertEquals("continuous", p.state)
            held[1]()                        // the replaced feeder's failure, said late
            assertEquals("the late failure says nothing", "continuous", p.state)
        } finally { MixPreview.deliver = { it() }; p.release() }
    }

    /** C1: a feeder's "fresh" said after its own failure (delivery reordered) doesn't clear the failure. */
    @Test fun aFeedersFreshSaidAfterItsOwnFailureDoesntClearIt() {
        val fails = java.util.concurrent.atomic.AtomicInteger(1)
        val plan = MixPlan(TrackFormat(1000, 2), 3000, listOf(TrackPlan(5, listOf(PlannedVoice(11, 0, 3000, { failingOnce(fails) })), null, { 1f })))
        val p = preview { _, _, _, _ -> ContinuousOrder.Ready(plan) }
        val held = java.util.Collections.synchronizedList(ArrayList<() -> Unit>())
        try {
            val e = MixPreview.entryOf(settled(p)!!.uri!!)!!
            MixPreview.deliver = { held += it }
            val f = e.attach(Any())
            failFeeder(f)
            val end = System.currentTimeMillis() + 2000
            while (held.size < 2 && System.currentTimeMillis() < end) Thread.sleep(2)
            held[1]()                        // its failure first
            assertTrue(p.state, p.state.startsWith("failed"))
            held[0]()                        // then its "fresh", late
            assertTrue("still failed: ${p.state}", p.state.startsWith("failed"))
        } finally { MixPreview.deliver = { it() }; p.release() }
    }

    /**
     * Play just before a clip's edge starts up to 0.6 s early (the composition player won't start a few frames before
     * a piece ends) – in the old path at a sound clip's edge too. With the continuous mix the sound has no such edge: a
     * sound clip's edge no longer moves the start; a picture's still does.
     */
    @Test fun aSoundClipsEdgeDoesntMoveTheStartWhenTheMixPlays() {
        val q = s.sequence!!
        val noPicture = s.copy(sequence = q.copy(video = emptyList()))
        // (A1: a sound clip ends at 3.0 s – 2.8 s is within the window before it)
        val old = se.gendut.klipp.engine.CutSeek.startSec(2.8, se.gendut.klipp.engine.CutSeek.edgesOf(noPicture, emptyList()))
        assertTrue("the old path starts early: $old", old < 2.8)
        assertEquals(2.8, se.gendut.klipp.engine.CutSeek.startSec(2.8, se.gendut.klipp.engine.CutSeek.edgesOf(noPicture, emptyList(), audio = false)), 0.0)
    }
}
