package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Test
import se.gendut.klipp.engine.CaptionSnap

/** A caption track as SubRip: its own captions only, in time order, numbered, timed to the millisecond. */
class CaptionSrtTest {
    /** The alpha.14 review's B07: a hidden track's captions are exported too (they were left out – "nothing to export"). */
    @Test fun aHiddenTracksCaptionsAreExported() {
        val shown = listOf(CaptionSnap(1, 1.0, 1.0, "Shown", track = 1))
        val hidden = listOf(CaptionSnap(7, 2.0, 1.0, "Hidden one", track = 2), CaptionSnap(8, 4.0, 1.0, "Hidden two", track = 2))
        val all = CaptionSrt.exportable(shown, hidden)
        assertEquals(2, CaptionSrt.count(all, 2))
        assertEquals("1\n00:00:02,000 --> 00:00:03,000\nHidden one\n\n2\n00:00:04,000 --> 00:00:05,000\nHidden two\n\n", CaptionSrt.of(all, 2))
        // (one listed in both lists is one caption)
        assertEquals(1, CaptionSrt.count(CaptionSrt.exportable(shown, shown), 1))
    }

    @Test fun aTracksCaptionsInOrderAsSrt() {
        val caps = listOf(
            CaptionSnap(3, 62.5, 2.25, "Second\nline two", track = 1),
            CaptionSnap(1, 1.0, 1.5, "First", track = 1),
            CaptionSnap(2, 2.0, 1.0, "Another track", track = 2),
            CaptionSnap(4, 3725.0004, 0.0004, "  ", track = 1),
            CaptionSnap(5, 3725.1, 1.0, "Hour\n\nblank line inside", track = 1),
        )
        assertEquals(
            "1\n00:00:01,000 --> 00:00:02,500\nFirst\n\n" +
                "2\n00:01:02,500 --> 00:01:04,750\nSecond\nline two\n\n" +
                "3\n01:02:05,100 --> 01:02:06,100\nHour\nblank line inside\n\n",
            CaptionSrt.of(caps, 1),
        )
        assertEquals(3, CaptionSrt.count(caps, 1))
        assertEquals("1\n00:00:02,000 --> 00:00:03,000\nAnother track\n\n", CaptionSrt.of(caps, 2))
        assertEquals("", CaptionSrt.of(caps, 9))
    }
}
