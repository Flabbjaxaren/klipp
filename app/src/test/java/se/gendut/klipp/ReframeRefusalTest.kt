package se.gendut.klipp

import kotlinx.coroutines.Job
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Auto reframe refused (a freeze frame) while another clip's reframe runs. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ReframeRefusalTest {
    @After fun tearDown() { AutoReframe.cancel(); AutoReframe.job = null; AutoReframe.message = null }

    /** M7: the refusal cancelled the reframe running on another clip, whose "Stopped" then took the reason's place. */
    @Test fun aRefusalLeavesAnotherClipsReframeRunning() {
        val running = Job()
        AutoReframe.job = running
        val told = mutableListOf<String>()
        AutoReframe.refuse("a freeze frame", told::add, clipId = 3)
        assertTrue("the other clip's reframe was stopped", running.isActive)
        assertEquals(listOf("a freeze frame"), told)
        // (the running one's card keeps its progress; its own message comes when it ends)
        assertNull(AutoReframe.message)
    }

    @Test fun aRefusalWithNothingRunningGivesTheReason() {
        AutoReframe.refuse("a freeze frame", null, clipId = 3)
        assertEquals("a freeze frame", AutoReframe.message)
    }

    /** The reason given is this clip's: a freeze frame's card shows it, not as another clip's. */
    @Test fun theReasonIsTheRefusedClips() {
        AutoReframe.refuse("a freeze frame", null, clipId = 7)
        assertEquals(7L, AutoReframe.messageFor)
    }

    /**
     * Review of M6: a start on a clip whose file is missing took the message for that clip while another clip's
     * reframe ran – the running one's card then showed the hint instead of its result, and the missing clip's card
     * showed that result as its own.
     */
    @Test fun aMissingFileLeavesAnotherClipsReframeItsMessage() {
        AutoReframe.job = Job()
        AutoReframe.fileMissing(clipId = 4)
        assertNull(AutoReframe.message)
        assertTrue("the message became the missing clip's", AutoReframe.messageFor != 4L)
    }

    @Test fun aMissingFileWithNothingRunningSaysSo() {
        AutoReframe.fileMissing(clipId = 4)
        assertEquals(4L, AutoReframe.messageFor)
        assertTrue(AutoReframe.message != null)
    }

    /** M10: started from the dock (a toast, the card closed), a missing file is said there – also while another runs. */
    @Test fun aMissingFileFromTheDockIsToasted() {
        val said = ArrayList<String>()
        AutoReframe.job = Job()
        AutoReframe.fileMissing(clipId = 4) { said += it }
        assertEquals(1, said.size)
        assertNull("the running one's card keeps its message", AutoReframe.message)
    }
}
