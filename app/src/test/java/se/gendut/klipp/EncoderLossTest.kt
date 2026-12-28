package se.gendut.klipp

import androidx.media3.transformer.KlippFrameLedger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which picture an encoder lost (KlippFrameLedger in the vendored transformer). */
class EncoderLossTest {
    private val step = 40_000L

    private fun KlippFrameLedger.send(t: Long, n: Long = t / step) = sent(t, n * 1_000_000)
    private fun KlippFrameLedger.back(t: Long) = returned(t, t, 100)

    @Test fun oneOf45000IsNamed() {
        val l = KlippFrameLedger()
        for (i in 0L until 45_000L) {
            l.send(i * step)
            // four in the encoder at a time
            if (i >= 4 && i - 4 != 31_234L) l.back((i - 4) * step)
        }
        for (i in 44_996L until 45_000L) l.back(i * step)
        assertEquals(
            "not returned: 1249360000 µs (frame 31235, 40000 µs after the one before, 4 waiting then, sent at 31234 ms, pause 1 ms)",
            l.report(),
        )
    }

    @Test fun anotherOrderIsNotALoss() {
        val l = KlippFrameLedger()
        for (i in 0L..6L) l.send(i * step)
        for (i in listOf(0L, 3L, 1L, 2L, 6L, 4L, 5L)) l.back(i * step)
        assertEquals("not returned: no time of its own", l.report())
    }

    @Test fun aRepeatedTimeIsSaid() {
        val l = KlippFrameLedger()
        for (t in listOf(0L, step, step, 2 * step)) l.send(t)
        for (t in listOf(0L, step, 2 * step)) l.back(t)
        val r = l.report()
        assertTrue(r, "no time of its own" in r)
        assertTrue(r, "times not forward: 1 (frame 3 at 40000 µs after 40000 µs)" in r)
    }

    @Test fun aChangedTimeIsNotTakenForALostPictureAlone() {
        val l = KlippFrameLedger()
        for (i in 0L..2L) l.send(i * step)
        l.back(0)
        l.back(step + 1)
        l.returned(2 * step, 0, 100)
        val r = l.report()
        assertTrue(r, "not returned: 40000 µs" in r)
        assertTrue(r, "never sent or twice: 1 (first 40001 µs)" in r)
        assertTrue(r, "time 0 replaced: 1" in r)
    }

    @Test fun anEncoderWithItsOwnTimesDoesNotFillTheMemory() {
        val l = KlippFrameLedger()
        for (i in 0L until 10_000L) { l.send(i * step); l.back(i * step + 7) }
        val r = l.report()
        assertTrue(r, "4096 in all" in r)
        assertTrue(r, "not followed: 5904" in r)
        assertFalse(r, r.length > 2_000)
    }
}
