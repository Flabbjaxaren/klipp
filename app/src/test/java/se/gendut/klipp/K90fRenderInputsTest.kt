package se.gendut.klipp

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.*


@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class K90fRenderInputsTest {
    private val title = TextSnap("T", 40.0, null, null)
    private val media = MediaInfo(1, "m", null, 100.0, true, false, 1920, 1080, 50.0, null, null)
    private fun clip(id: Long = 1, start: Double = 0.0, dur: Double = 10.0, speed: Double = 1.0, item: Long = 1) =
        ClipSnap(id, item, "c", start, dur, 0.0, speed, null)
    private fun track(id: Long, clips: List<ClipSnap>, tr: List<TransitionSnap> = emptyList(), on: Boolean = true) =
        TrackSnap(id, "V$id", false, false, clips, transitions = tr, enabled = on)
    private fun snap(vararg t: TrackSnap, fps: Double = 50.0) = Snapshot(0.0, fps, false, false,
        listOf(media), SequenceSnap(1920, 1080, 20.0, t.toList(), emptyList()))
    private fun one(vararg c: ClipSnap, fps: Double = 50.0) = snap(track(1, c.toList()), fps = fps)
    private fun eq(expected: Double, actual: Double) = assertEquals(expected, actual, 1e-9)
    private fun check(s: Snapshot, a: Double, roll: Double, rollFor: Double, hasUri: Boolean = false) {
        eq(roll, RenderCache.preRoll(s, a))
        eq(rollFor, RenderCache.preRollFor(RuntimeEnvironment.getApplication(), s, { if (hasUri) android.net.Uri.parse("file:///no-media.mp4") else null }, a, true))
    }

    @Test fun fallbackAndGrid() {
        check(one(clip()), 2.0, 0.07, 0.08)
        check(one(clip()), 2.01, 0.07, 0.07)
        check(one(clip()), 2.013, 0.07, 0.073)
        check(one(clip(item = 99)), 2.0, 0.25, 0.26)
        check(one(clip(speed = 0.0)), 2.0, 0.07, 0.08, hasUri = true)
        check(one(clip(speed = -2.0).copy(reverse = true)), 2.0, 0.045, 0.06, hasUri = true)
        check(one(clip(speed = 0.0).copy(hold = 1.0)), 2.0, 0.07, 0.08, hasUri = true)
        check(one(clip(speed = 0.01)), 2.0, 1.0, 1.0, hasUri = true)
        check(one(clip()), 0.03, 0.03, 0.03)
        check(one(clip()), 0.0, 0.0, 0.0)
    }

    @Test fun titlesDisabledAndNeighbours() {
        val t = clip(item = 99).copy(text = title)
        check(one(t), 2.0, 0.25, 0.0)
        check(one(t), 2.01, 0.25, 0.01)
        check(snap(track(1, listOf(clip())), track(2, listOf(t.copy(id = 2)))), 2.0, 0.25, 0.26)
        check(one(clip().copy(enabled = false)), 2.0, 0.0, 0.0)
        val before = clip(id = 1, dur = 2.0, speed = 0.01)
        val after = clip(id = 2, start = 2.5, speed = 0.01)
        check(one(before, after), 2.0, 0.0, 0.0)
        check(one(before, clip(id = 3, start = 2.0), after), 2.0, 0.07, 0.08)
    }

    @Test fun nullSequenceAndZeroFps() {
        check(one(clip()).copy(sequence = null), 2.0, 0.0, 0.0)
        check(one(clip(), fps = 0.0), 2.0, 0.09, 0.09)
    }

    @Test fun transitionWindows() {
        assertTrue(TransitionType.of("whip").moves)
        assertFalse(TransitionType.of("cross_dissolve").moves)
        fun tr(id: Long, start: Double, from: Long?, to: Long?, fx: String = "whip", dur: Double = 0.5) =
            TransitionSnap(id, fx, start, dur, from, to)
        val titles = track(1, listOf(clip(9).copy(text = title)))
        val low = track(2, listOf(clip(1), clip(2)), listOf(tr(1, 1.0, 1, 2, "cross_dissolve"), tr(2, 2.0, null, 1)))
        val up = track(3, listOf(clip(11), clip(12), clip(13).copy(text = title)), listOf(
            tr(3, 3.0, null, 11), tr(4, 4.0, 12, null), tr(5, 5.0, null, 11, "cross_dissolve"),
            tr(6, 6.0, null, null), tr(7, 7.0, 11, 12, dur = 0.0), tr(8, 8.0, 11, 12, dur = -0.5),
            tr(9, 9.0, 13, 11), tr(10, 10.0, 11, 13), tr(11, 11.0, null, 13), tr(12, 12.0, 11, 12, "cross_dissolve")))
        val off = track(4, listOf(clip(21), clip(22)), listOf(tr(13, 13.0, 21, 22)), on = false)
        val s = snap(titles, low, up, off)
        val twoSided = listOf(1.0..1.5, 12.0..12.5)
        val withEdges = listOf(1.0..1.5, 3.0..3.5, 4.0..4.5, 12.0..12.5)
        assertEquals(withEdges, RenderCache.transitionWindows(s, edges = true))
        assertEquals(twoSided, RenderCache.transitionWindows(s, edges = false))
        assertEquals(twoSided, RenderCache.transitionWindows(s)) // SDK 35: edges off
        assertTrue(RenderCache.transitionWindows(s.copy(sequence = null), edges = true).isEmpty())
    }
}
