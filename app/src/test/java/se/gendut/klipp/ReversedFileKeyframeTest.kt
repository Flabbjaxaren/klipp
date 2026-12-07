package se.gendut.klipp

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.AudioPlanner
import se.gendut.klipp.engine.ClipSnap
import se.gendut.klipp.engine.Kf
import se.gendut.klipp.engine.KfKeys
import se.gendut.klipp.engine.Reversals
import se.gendut.klipp.engine.Snapshot
import se.gendut.klipp.engine.at
import se.gendut.klipp.engine.playable
import se.gendut.klipp.engine.secToTicks
import java.io.File

/**
 * A reversed clip plays forwards from its reversed file once that is ready ([Reversals.rewrite]), so the played clip's
 * `reverse` is false. Its keyframes still run backwards in media time (the engine's), so holds and eases must be
 * evaluated as on the reversed clip – in the picture ([at]) and the heard level ([AudioPlanner]) – not as on a forward
 * clip, which turned them round as soon as the file was ready.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ReversedFileKeyframeTest {
    @After fun clear() { Reversals.clearForTest() }

    private fun snap(): Snapshot =
        Snapshot.parse(JSONObject(javaClass.classLoader!!.getResource("snapshot_fx.json")!!.readText()))

    /** A key at media time [mediaSec] as the bridge reports it on a reversed clip: timeline time mirrored. */
    private fun key(c: ClipSnap, mediaSec: Double, v: Double, interp: String): Kf {
        val t = c.start + (c.sourceIn + c.duration * kotlin.math.abs(c.speed) - mediaSec) / kotlin.math.abs(c.speed)
        return Kf(secToTicks(mediaSec), t, listOf(v), interp, 1.0 / 3, 1.0 / 3)
    }

    /** Clips 13 (video) and 14 (audio, source 5–8 s at 3–6 s) reversed, with scale and level keyed [first] → [second]. */
    private fun keyed(first: String, second: String): Snapshot {
        val s = snap()
        val q = s.sequence!!
        fun ClipSnap.withKeys(): ClipSnap {
            val r = copy(reverse = true)
            val m0 = r.sourceIn; val m1 = r.sourceIn + r.duration
            val scale = listOf(key(r, m0, 20.0, first), key(r, m1, 120.0, second)).sortedBy { it.t }
            val level = listOf(key(r, m0, -30.0, first), key(r, m1, 0.0, second)).sortedBy { it.t }
            return r.copy(kf = mapOf(KfKeys.SCALE to scale, KfKeys.LEVEL to level))
        }
        return s.copy(sequence = q.copy(
            video = q.video.map { t -> t.copy(clips = t.clips.map { if (it.id == 13L) it.withKeys() else it }) },
            audio = q.audio.map { t -> t.copy(clips = t.clips.map { if (it.id == 14L) it.withKeys() else it }) },
        ))
    }

    private fun times() = (0 until 120).map { 3.0 + 3.0 * (it + 0.5) / 120 }

    private fun check(first: String, second: String) {
        val s = keyed(first, second)
        val ov = s.sequence!!.video[0].clips.first { it.id == 13L }
        val oa = s.sequence!!.audio[0].clips.first { it.id == 14L }
        Reversals.putForTest(1, "content://a", 4.0, 9.0, File("v.mp4"), File("a.wav"))
        val p = s.playable()
        val v = p.sequence!!.video[0].clips.first { it.id == 13L }
        val a = p.sequence!!.audio[0].clips.first { it.id == 14L }
        // the reversed files are played (forwards)
        assertTrue(v.item < 0 && a.item < 0)
        assertFalse(v.reverse || a.reverse)
        val piece = AudioPlanner.plan(p.sequence!!.audio[0]) { null }.base.first { it.clip == 14L }
        var differs = false
        for (t in times()) {
            val want = ov.at(t)
            assertEquals("$first→$second picture at $t", want.scale, v.at(t).scale, 1e-6)
            assertEquals("$first→$second level at $t", oa.at(t).levelDb, piece.levelAt(t), 1e-6)
            // a forward reading of the same keys gives another curve (else this check would prove nothing)
            if (kotlin.math.abs(ov.copy(reverse = false).at(t).scale - want.scale) > 1e-3) differs = true
        }
        assertTrue("$first→$second: forward and reversed curves should differ", differs)
    }

    @Test fun holdOnTheMediaEarlierKeyStaysOnceTheFileIsReady() = check("Hold", "Linear")

    @Test fun easeOutOnTheMediaEarlierKeyStaysOnceTheFileIsReady() = check("EaseOut", "Linear")

    @Test fun easeInOnTheMediaLaterKeyStaysOnceTheFileIsReady() = check("Linear", "EaseIn")

    /** A forward clip is not rewritten and evaluates forwards as before. */
    @Test fun aForwardClipIsUnchanged() {
        val c = ClipSnap(1, 1, "c", 3.0, 3.0, 5.0, 1.0, null)
        Reversals.putForTest(1, "content://a", 4.0, 9.0, File("v.mp4"), File("a.wav"))
        val r = Reversals.rewrite(c, false)
        assertEquals(c, r)
    }
}
