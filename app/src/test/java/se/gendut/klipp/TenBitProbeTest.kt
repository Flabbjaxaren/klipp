package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import se.gendut.klipp.engine.TenBitProbe
import se.gendut.klipp.engine.TenBitProbe.Answer

/** What a try-out of the 10-bit encoder is taken to mean (the encode itself needs a phone). */
class TenBitProbeTest {
    @Test fun stuckOnlyWhenEightBitsWorkAtTheSameTime() {
        assertEquals(Answer.WORKS, TenBitProbe.decide({ true }, { error("not asked") }))
        assertEquals(Answer.STUCK, TenBitProbe.decide({ false }, { true }))
        assertEquals("a busy encoder", Answer.UNKNOWN, TenBitProbe.decide({ false }, { false }))
        assertEquals(Answer.UNKNOWN, TenBitProbe.decide({ false }, { null }))
        assertEquals(Answer.UNKNOWN, TenBitProbe.decide({ null }, { error("not asked") }))
    }

    @Test fun theAnswerIsKeptForThisSystemOnly() {
        assertEquals(true, TenBitProbe.parse(TenBitProbe.kept(true, "a"), "a"))
        assertEquals(false, TenBitProbe.parse(TenBitProbe.kept(false, "a"), "a"))
        assertNull("another system version: tried again", TenBitProbe.parse(TenBitProbe.kept(false, "a"), "b"))
        assertNull(TenBitProbe.parse(null, "a"))
    }
}
