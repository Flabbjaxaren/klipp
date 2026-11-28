package se.gendut.klipp

import android.graphics.Bitmap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The scrub preview's grading: one small size for every still, and which graded still is shown while the finger moves. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ScrubGradeTest {
    /** A full frame and a scrub frame come out at the same size – the film's programs aren't rebuilt between them. */
    @Test fun everyStillOfAScrubIsGradedAtOneSize() {
        val full = scrubSized(Bitmap.createBitmap(1080, 1920, Bitmap.Config.ARGB_8888))
        val small = scrubSized(Bitmap.createBitmap(180, 320, Bitmap.Config.ARGB_8888))
        assertEquals(SCRUB_GRADE_PX, full.height)
        assertEquals(full.width to full.height, small.width to small.height)
        assertEquals(360, full.width)
    }

    /**
     * Scrubbing fast, the place moves on past the still's lag while a still is graded: the newest graded still is shown
     * (it was the ungraded one) – but not an old one, nor one of a still from elsewhere.
     */
    @Test fun aFreshGradeIsShownWhileScrubbingFast() {
        assertTrue(showGraded(moving = true, scrubbing = true, nearNow = false, nearThen = true, ageMs = 120, sameFrame = false))
        assertFalse(showGraded(moving = true, scrubbing = true, nearNow = false, nearThen = true, ageMs = 600, sameFrame = false))
        assertFalse(showGraded(moving = true, scrubbing = true, nearNow = false, nearThen = false, ageMs = 50, sameFrame = false))
        // (a slider dragged: only near the place, as before)
        assertFalse(showGraded(moving = true, scrubbing = false, nearNow = false, nearThen = true, ageMs = 50, sameFrame = false))
        assertTrue(showGraded(moving = false, scrubbing = false, nearNow = false, nearThen = false, ageMs = 9_999, sameFrame = true))
    }
}
