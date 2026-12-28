package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import se.gendut.klipp.engine.EncoderProbe.Spec

/** The encoder probe's picture times and limits. Its count of the output (Tally) is private and not tested here. */
class EncoderProbeTest {
    private val rates = listOf(1, 24, 25, 30, 60, 240)
    private val starts = listOf(0L, 1L, 33_333L, 1_800_000_000L, 1_000_000_000_000L)

    @Test fun timesAreRoundedDownFromTheStart() {
        assertEquals(listOf(0L, 33_333L, 66_666L, 100_000L), (0..3).map { Spec(fps = 30).ptsUs(it) })
        assertEquals(listOf(7L, 40_007L, 80_007L), (0..2).map { Spec(fps = 25, startUs = 7).ptsUs(it) })
        // Past what an Int holds, in µs
        assertEquals(1_000_000_000_000L + 199_999_000_000L, Spec(frames = 200_000, fps = 1, startUs = 1_000_000_000_000L).ptsUs(199_999))
    }

    @Test fun everyPictureIsFoundAtItsOwnTimeAlone() {
        for (fps in rates) for (start in starts) {
            val s = Spec(frames = 1000, fps = fps, startUs = start)
            for (k in 0 until 1000) {
                val us = s.ptsUs(k)
                assertEquals("$fps fps from $start", k, s.indexAt(us))
                assertEquals("$fps fps from $start, 1 µs early", -1, s.indexAt(us - 1))
                assertEquals("$fps fps from $start, 1 µs late", -1, s.indexAt(us + 1))
            }
        }
    }

    @Test fun timesOutsideTheFilmHaveNoPicture() {
        for (fps in rates) for (start in starts) {
            val s = Spec(frames = 10, fps = fps, startUs = start)
            assertEquals(9, s.indexAt(s.ptsUs(9)))
            assertEquals(-1, s.indexAt(s.ptsUs(10)))
            assertEquals(-1, s.indexAt(s.ptsUs(-1)))
        }
        // The film starts later: a time counted from 0 is not its first picture
        assertEquals(-1, Spec(startUs = 1_000_000).indexAt(0))
        val one = Spec(frames = 1)
        assertEquals(0, one.indexAt(0))
        assertEquals(-1, one.indexAt(40_000))
    }

    @Test fun aGapAndAnotherOrderDontMoveTheOtherPictures() {
        val s = Spec(frames = 8, fps = 30, startUs = 500)
        // As with B-frames, and picture 5 never came out
        val out = listOf(0, 3, 1, 2, 7, 4, 6)
        assertEquals(out, out.map { s.indexAt(s.ptsUs(it)) })
    }

    @Test fun theLimitsThemselvesAreAllowed() {
        Spec().check()
        Spec(frames = 1, startUs = 0, fps = 1, mbps = 0.1, gopSec = 0f, operatingRate = 0, timeoutSec = 1, stallSec = 1).check()
        Spec(frames = 200_000, startUs = 1_000_000_000_000L, fps = 240, mbps = 200.0, gopSec = 60f, operatingRate = Int.MAX_VALUE,
            timeoutSec = 3600, stallSec = 120).check()
    }

    @Test fun valuesPastTheLimitsAreRefusedByName() {
        val refused = listOf(
            "frames" to Spec(frames = 0), "frames" to Spec(frames = 200_001),
            "start_us" to Spec(startUs = -1), "start_us" to Spec(startUs = 1_000_000_000_001L),
            "fps" to Spec(fps = 0), "fps" to Spec(fps = 241),
            "mbps" to Spec(mbps = 0.09), "mbps" to Spec(mbps = 200.1), "mbps" to Spec(mbps = Double.NaN),
            "gop_s" to Spec(gopSec = -0.1f), "gop_s" to Spec(gopSec = 60.1f),
            "operating_rate" to Spec(operatingRate = -1),
            "timeout_s" to Spec(timeoutSec = 0), "timeout_s" to Spec(timeoutSec = 3601),
            "stall_s" to Spec(stallSec = 0), "stall_s" to Spec(stallSec = 121),
        )
        for ((i, r) in refused.withIndex()) {
            val e = assertThrows("case $i, ${r.first}", IllegalArgumentException::class.java) { r.second.check() }
            assertEquals("case $i", r.first, e.message?.substringBefore(':'))
        }
    }
}
