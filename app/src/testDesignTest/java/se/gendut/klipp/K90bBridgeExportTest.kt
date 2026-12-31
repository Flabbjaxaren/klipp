package se.gendut.klipp

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.FrameHolds
import se.gendut.klipp.engine.VideoStill

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class K90bBridgeExportTest {
    @get:Rule val bridge = K75BridgeCalls()

    private fun latch(op: String, vararg args: Pair<String, Any?>): String {
        val reply = bridge.tool("export_latch", "op" to op, *args)
        assertFalse(reply.text, reply.error)
        return reply.text
    }

    private fun restoring(block: () -> Unit) {
        assertTrue(BuildConfig.TEST_HOOKS)
        val wait = FrameHolds.shortWaitForTest
        val grab = FrameHolds.grabberForTest
        val start = VideoStill.holdStartForTest
        val starts = VideoStill.holdStartReads.get()
        val stop = VideoStill.holdStopForTest
        val stops = VideoStill.holdStopReads.get()
        val cancel = VideoStill.cancelFailsForTest
        try { block() } finally {
            FrameHolds.shortWaitForTest = wait
            FrameHolds.grabberForTest = grab
            VideoStill.holdStartForTest = start
            VideoStill.holdStartReads.set(starts)
            VideoStill.holdStopForTest = stop
            VideoStill.holdStopReads.set(stops)
            VideoStill.cancelFailsForTest = cancel
        }
    }

    @Test fun shortWait() = restoring {
        assertEquals("freeze frames' first reads wait only: (40, 1)", latch("hold_short_wait"))
        assertEquals(40L to 1, FrameHolds.shortWaitForTest)
        latch("hold_short_wait", "ms" to 120, "tries" to 3)
        assertEquals(120L to 3, FrameHolds.shortWaitForTest)
        assertEquals("freeze frames' first reads wait only: null", latch("hold_short_wait", "on" to false))
        assertNull(FrameHolds.shortWaitForTest)
    }

    @Test fun holdStartAndStop() = restoring {
        latch("hold_start", "ms" to 250, "reads" to 3)
        assertEquals(250L, VideoStill.holdStartForTest)
        assertEquals(3, VideoStill.holdStartReads.get())
        latch("hold_stop", "ms" to 400, "reads" to 2)
        assertEquals(400L, VideoStill.holdStopForTest)
        assertEquals(2, VideoStill.holdStopReads.get())
        latch("hold_start", "ms" to -5)
        latch("hold_stop", "ms" to -5)
        assertEquals(0L, VideoStill.holdStartForTest)
        assertEquals(0L, VideoStill.holdStopForTest)
        assertEquals(1, VideoStill.holdStartReads.get())
        assertEquals(1, VideoStill.holdStopReads.get())
    }

    @Test fun cancelFailsAndGrabHolds() = restoring {
        for (on in listOf(true, false)) {
            assertEquals("chain reads' cancel reported failed: $on", latch("cancel_fails", "on" to on))
            assertEquals(on, VideoStill.cancelFailsForTest)
            assertEquals("freeze frames from the frame grabber: $on", latch("grab_holds", "on" to on))
            assertEquals(on, FrameHolds.grabberForTest)
        }
    }

    @Test fun unknownOp() = restoring {
        val before = latch("status")
        for ((tool, message) in listOf("export_latch" to "op is arm, release", "encoder_probe" to "op: run, status, cancel", "frame_probe" to "op is arm or save")) {
            val reply = bridge.tool(tool, "op" to "k90b_unknown")
            assertTrue(tool, reply.error)
            assertTrue(reply.text, reply.text.contains(message))
        }
        assertEquals(before, latch("status"))
    }
}
