package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import se.gendut.klipp.engine.ClipSnap
import se.gendut.klipp.engine.FrameEdges
import se.gendut.klipp.engine.SequenceSnap
import se.gendut.klipp.engine.TrackSnap
import se.gendut.klipp.engine.TransitionSnap

class FrameEdgesTest {
    private fun clip(id: Long, start: Double, end: Double, speed: Double = 1.0) = ClipSnap(id, 1, "c$id", start, end - start, 5.0, speed, null)
    private fun q(vararg t: TrackSnap, end: Double = 20.0) = SequenceSnap(1920, 1080, end, t.toList(), listOf(TrackSnap(9, "A1", false, false, listOf(clip(99, 0.0, 3.0769)))))
    private fun track(vararg c: ClipSnap, x: List<TransitionSnap> = emptyList()) = TrackSnap(1, "V1", false, false, c.toList(), transitions = x)
    private val rates = listOf(24000.0 / 1001, 24.0, 25.0, 30000.0 / 1001, 30.0, 50.0, 60000.0 / 1001, 60.0, 120.0)

    @Test fun onTheFramesNothingIsTouched() {
        for (f in rates) {
            val s = q(track(clip(1, 0.0, 100 / f), clip(2, 100 / f, 211 / f), clip(3, 250 / f, 300 / f)))
            assertSame(s, FrameEdges.of(s, f))
        }
    }

    @Test fun theSliverBeforeAClipIsClosedAndAWholeFrameStays() {
        for (f in rates) for (off in listOf(-0.4, -0.01, 0.01, 0.12, 0.4)) {
            val s = q(track(clip(1, 0.0, (100 + off) / f), clip(2, 100 / f, 200 / f), clip(3, (201 + off) / f, 300 / f)))
            val c = FrameEdges.of(s, f).video[0].clips
            assertEquals(c[0].end, c[1].start, 1e-9)
            assertEquals(1 / f, c[2].start - c[1].end, 1e-9)
            assertEquals(100 / f, c[1].start, 1e-9)
            c.forEach { assertEquals(5.0, it.sourceIn, 0.0) }
        }
    }

    /** Many clips off the frames: every edge within half a frame of its own, in order, none past its source. */
    @Test fun nothingAddsUp() {
        for (f in rates) {
            var t = 0.0
            val clips = (1..200L).map { i -> val d = 0.7 + (i % 13) * 0.0137; clip(i, t, t + d).also { t += d } }
            val s = q(track(*clips.toTypedArray()), end = t)
            val on = FrameEdges.of(s, f)
            assertEquals(s.audio, on.audio); assertEquals(s.duration, on.duration, 0.0)
            on.video[0].clips.forEachIndexed { i, c ->
                assertTrue(kotlin.math.abs(c.start - clips[i].start) <= 0.5 / f + 1e-9 && kotlin.math.abs(c.end - clips[i].end) <= 0.5 / f + 1e-9)
                if (i > 0) assertEquals(on.video[0].clips[i - 1].end, c.start, 1e-9)
                if (i < 199) assertTrue("the last frame lies before the out point", (Math.round(c.duration * f) - 1) / f < clips[i].duration)
            }
            // the film's own end is where it was
            assertEquals(t, on.video[0].clips.last().end, 1e-9)
        }
    }

    @Test fun aTransitionsEdgesTitlesAndTinyClipsAreLeft() {
        val a = clip(1, 0.0, 2.004); val b = clip(2, 2.004, 4.004); val c = clip(3, 4.004, 6.0)
        val x = TransitionSnap(7, "dissolve", 1.8, 0.4, 1, 2)
        val r = FrameEdges.of(q(track(a, b, c, x = listOf(x))), 30.0).video[0].clips
        assertEquals(2.004, r[0].end, 0.0); assertEquals(2.004, r[1].start, 0.0)
        assertEquals(4.0, r[1].end, 1e-9); assertEquals(4.0, r[2].start, 1e-9)
        // a fade out on the first clip alone: the clip after it keeps to the same edge
        val fade = FrameEdges.of(q(track(a, b, x = listOf(TransitionSnap(8, "fade", 1.6, 0.404, 1, null)))), 30.0).video[0].clips
        assertEquals(fade[0].end, fade[1].start, 0.0)
        val title = clip(4, 1.004, 2.004).copy(text = se.gendut.klipp.engine.TextSnap("T", 24.0, null, null))
        assertEquals(title, FrameEdges.of(q(track(title, clip(5, 3.004, 4.0))), 30.0).video[0].clips[0])
        val tiny = clip(6, 1.001, 1.009)
        assertEquals(tiny, FrameEdges.of(q(track(tiny)), 30.0).video[0].clips[0])
        // nor laid over by the clip after it
        val after = FrameEdges.of(q(track(tiny, clip(7, 1.009, 2.004))), 30.0).video[0].clips
        assertEquals(1.009, after[1].start, 0.0); assertEquals(2.0, after[1].end, 1e-9)
    }

    @Test fun aReversedClipKeepsItsFirstFrame() {
        val c = clip(1, 1.004, 3.02, speed = 2.0).copy(reverse = true)
        val on = FrameEdges.of(q(track(c)), 30.0).video[0].clips[0]
        assertEquals(1.0, on.start, 1e-9)
        assertEquals(c.sourceAt(c.start), on.sourceAt(on.start), 1e-9)
    }
}
