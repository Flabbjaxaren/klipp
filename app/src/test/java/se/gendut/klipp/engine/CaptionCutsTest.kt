package se.gendut.klipp.engine

import org.junit.Assert.assertEquals
import org.junit.Test

/** The cuts captions keep to: those that are seen. */
class CaptionCutsTest {
    private var id = 0L
    private fun clip(start: Double, end: Double, item: Long = ++id + 100, sourceIn: Double = 0.0) = ClipSnap(++id, item, "c", start, end - start, sourceIn, 1.0, null)
    private fun track(vararg c: ClipSnap, enabled: Boolean = true, transitions: List<TransitionSnap> = emptyList()) =
        TrackSnap(++id, "V", false, false, c.toList(), transitions = transitions, enabled = enabled)
    private fun cuts(vararg v: TrackSnap, audio: List<TrackSnap> = emptyList(), duration: Double = 10.0) =
        CaptionCuts.visible(SequenceSnap(1920, 1080, duration, v.toList(), audio))

    @Test fun cutsAndGapsButNotTheEnds() {
        assertEquals(listOf(4.0, 6.0, 7.0), cuts(track(clip(0.0, 4.0), clip(4.0, 6.0), clip(7.0, 10.0))))
        assertEquals(emptyList<Double>(), cuts(track(clip(0.0, 10.0))))
        assertEquals(emptyList<Double>(), cuts())
    }

    @Test fun aCutUnderACoveringClipIsNotSeen() {
        assertEquals(listOf(3.0, 6.0), cuts(track(clip(0.0, 4.0), clip(4.0, 10.0)), track(clip(3.0, 6.0))))
    }

    @Test fun aSmallPictureOnTopHidesNothing() {
        assertEquals(listOf(4.0), cuts(track(clip(0.0, 4.0), clip(4.0, 10.0)), track(clip(3.0, 6.0).copy(scale = 30.0))))
        assertEquals(listOf(4.0), cuts(track(clip(0.0, 4.0), clip(4.0, 10.0)), track(clip(3.0, 6.0).copy(opacity = 50.0))))
    }

    @Test fun hiddenTracksClipsTurnedOffAndTitles() {
        val base = track(clip(0.0, 10.0))
        assertEquals(emptyList<Double>(), cuts(base, track(clip(3.0, 6.0), enabled = false)))
        assertEquals(emptyList<Double>(), cuts(base, track(clip(3.0, 6.0).copy(enabled = false))))
        assertEquals(emptyList<Double>(), cuts(base, track(clip(3.0, 6.0).copy(text = TextSnap("Hej", 60.0, null, null)))))
    }

    @Test fun aClipMerelySplitRunsOn() {
        assertEquals(emptyList<Double>(), cuts(track(clip(0.0, 4.0, 1, 2.0), clip(4.0, 10.0, 1, 6.0))))
        // something taken out between the halves, or the second half moved in closer
        assertEquals(listOf(4.0), cuts(track(clip(0.0, 4.0, 1, 2.0), clip(4.0, 10.0, 1, 8.0))))
        assertEquals(listOf(4.0), cuts(track(clip(0.0, 4.0, 1, 2.0), clip(4.0, 10.0, 1, 6.0).copy(scale = 130.0))))
    }

    @Test fun aLongTransitionHasNoCut() {
        val a = clip(0.0, 4.0); val b = clip(4.0, 10.0)
        fun x(s: Double, d: Double) = listOf(TransitionSnap(900, "cross", s, d, a.id, b.id))
        assertEquals(emptyList<Double>(), cuts(track(a, b, transitions = x(3.5, 1.0))))
        assertEquals(listOf(4.0), cuts(track(a, b, transitions = x(3.95, 0.1))))
    }

    @Test fun soundBeforeOrAfterItsPictureIsNoCut() {
        val sound = track(clip(0.0, 3.2), clip(3.2, 10.0))
        assertEquals(listOf(4.0), cuts(track(clip(0.0, 4.0), clip(4.0, 10.0)), audio = listOf(sound)))
    }
}
