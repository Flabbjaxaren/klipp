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
    private val s = Snapshot.parse(JSONObject(javaClass.classLoader!!.getResource("snapshot_audio.json")!!.readText()))
    private val uriOf: (Long) -> Uri? = { Uri.parse("file:///m/$it.mp4") }

    private fun settled(p: ContinuousPreview): ContinuousExport.Mix? {
        val end = System.currentTimeMillis() + 5000
        var m = p.update(s, uriOf, "p#1", 1f)
        while (p.state == "preparing") { check(System.currentTimeMillis() < end) { "never planned" }; Thread.sleep(5); m = p.update(s, uriOf, "p#1", 1f) }
        return m
    }

    private fun preview(planner: (Snapshot, (Long) -> Uri?, Float, android.content.Context) -> ContinuousOrder) =
        ContinuousPreview(ApplicationProvider.getApplicationContext(), { true }, planner)

    @Test fun aPlanningThatFailsIsAFailureNotTheOldPath() {
        val p = preview { _, _, _, _ -> throw IllegalStateException("a bug") }
        try {
            val m = settled(p)
            assertTrue("state: ${p.state}", p.state.startsWith("failed: IllegalStateException: a bug"))
            assertTrue("no sound, not the old path (null would play the old pieces)", m != null && m.uri == null)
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
