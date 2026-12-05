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
    @After fun tearDown() { AutoReframe.cancel(); AutoReframe.message = null }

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
}
