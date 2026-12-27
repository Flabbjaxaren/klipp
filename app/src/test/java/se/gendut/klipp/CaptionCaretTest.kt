package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CaptionCaretTest {
    @Test fun onlyAnInteriorWordGapCounts() {
        val text = "  Hej  hej!  "
        for (i in -1..text.length + 1) assertEquals(if (i in 5..7) 1 else null, captionCaretGap(text, i))
        assertEquals(2, captionCaretGap("Hej hej\nigen", 8))
        assertNull(captionCaretGap("🚗", 1))
    }

    @Test fun roundingDoesNotMoveRepeatedWords() {
        val text = "Hej\nhej hej igen"
        for (fps in listOf(25.0, 30000.0 / 1001)) {
            val cut = captionCaretCut(text, 2, 1.0, 3.0, fps, listOf(1.0, 1.201, 1.205, 2.2))!!
            assertEquals(Math.round(1.205 * fps), cut.first)
            assertEquals("Hej\nhej" to "hej igen", cut.second)
        }
    }

    @Test fun missingTimesUseTextShareWithinAvailableFrames() {
        val text = "Ja visst"
        assertEquals(75L, captionCaretCut(text, 1, 0.0, 8.0, 25.0, listOf(0.1))!!.first)
        assertEquals(1L, captionCaretCut(text, 1, 0.0, 0.08, 25.0, listOf(0.0, 0.079))!!.first)
        assertNull(captionCaretCut(text, 1, 0.0, 0.04, 25.0, null))
        assertNull(captionCaretCut(text, 2, 0.0, 8.0, 25.0, null))
    }
}
