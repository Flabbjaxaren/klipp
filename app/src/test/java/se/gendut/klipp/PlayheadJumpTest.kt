package se.gendut.klipp

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** When the timeline goes to the playhead during playback (the trial: played from the end, it stayed at the end). */
class PlayheadJumpTest {
    @Test fun backToTheStartIsAJumpPlaybackIsNot() {
        assertTrue(playheadJumped(90f, 0f))
        assertTrue(playheadJumped(10f, 40f))
        assertFalse(playheadJumped(10f, 10.033f))
        assertFalse("a late picture", playheadJumped(10f, 10.4f))
        assertFalse("the clock's small step back", playheadJumped(10f, 9.99f))
    }
}
