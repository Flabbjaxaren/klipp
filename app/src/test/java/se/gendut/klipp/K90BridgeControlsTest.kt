package se.gendut.klipp

import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.KlippHdrOutput
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.EncoderTuning
import se.gendut.klipp.engine.ExportLatch
import se.gendut.klipp.engine.ExportTestPoints
import se.gendut.klipp.engine.FrameHolds
import se.gendut.klipp.engine.VideoStill
import se.gendut.klipp.engine.mix.StallTest

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class K90BridgeControlsTest {
    private var restore: () -> Unit = {}

    @Before fun save() {
        val mode = StallTest.mode
        val atUs = StallTest.atUs
        val times = StallTest.times
        val keys = EncoderTuning.testKeys
        val rate = DefaultEncoderFactory.klippKeepOperatingRate
        val start = VideoStill.holdStartForTest
        val startReads = VideoStill.holdStartReads.get()
        val stop = VideoStill.holdStopForTest
        val stopReads = VideoStill.holdStopReads.get()
        val wait = FrameHolds.shortWaitForTest
        val hdr = KlippHdrOutput.noHdrEncoderForTest
        restore = {
            StallTest.mode = mode
            StallTest.atUs = atUs
            StallTest.times = times
            EncoderTuning.testKeys = keys
            DefaultEncoderFactory.klippKeepOperatingRate = rate
            VideoStill.holdStartForTest = start
            VideoStill.holdStartReads.set(startReads)
            VideoStill.holdStopForTest = stop
            VideoStill.holdStopReads.set(stopReads)
            FrameHolds.shortWaitForTest = wait
            KlippHdrOutput.noHdrEncoderForTest = hdr
        }
    }

    @After fun reset() = restore()

    private fun call(name: String, vararg args: Pair<String, Any?>): String =
        (K75BridgeCalls.function(name, JSONObject::class.java)
            .invoke(McpBridge, k75Json(*args)) as JSONArray)
            .getJSONObject(0).getString("text")

    private fun latch(on: Boolean, block: () -> Unit) {
        val old = ExportLatch.enabled
        try {
            ExportLatch.enabled = on
            block()
        } finally {
            ExportLatch.enabled = old
        }
    }

    private fun preservingFailures(block: () -> Unit) = latch(true) {
        val fail = ExportTestPoints.takeFailure(100)
        val refuse = ExportTestPoints.takeRefusal()
        try {
            block()
        } finally {
            ExportTestPoints.takeFailure(100)
            ExportTestPoints.takeRefusal()
            if (fail) ExportTestPoints.failNextEncode()
            if (refuse) ExportTestPoints.refuseNextStart()
        }
    }

    private fun assertFails(message: String, block: () -> Unit) {
        val error = runCatching(block).exceptionOrNull()
        assertNotNull(error)
        val messages = generateSequence(error) { it.cause }.mapNotNull { it.message }.joinToString()
        assertTrue(messages, message in messages)
    }

    @Test fun stallTakesOnlyFromBoundaryAndCountsDown() {
        assertEquals("stall test: mode 1 from 1500 ms, 2 times",
            call("stallTest", "mode" to "seek", "seconds" to 1.5, "times" to 2))
        assertFalse(StallTest.take(1_499_999))
        assertEquals(2, StallTest.times)
        assertTrue(StallTest.take(1_500_000))
        assertTrue(StallTest.take(1_500_001))
        assertFalse(StallTest.take(1_500_001))
        assertEquals(0, StallTest.times)
    }

    @Test fun stallModes() {
        call("stallTest", "mode" to "keep")
        assertEquals(StallTest.KEEP, StallTest.mode)
        assertEquals(0L, StallTest.atUs)
        assertEquals(1, StallTest.times)
        call("stallTest", "mode" to "off", "times" to 5)
        assertEquals(StallTest.OFF, StallTest.mode)
        assertEquals(0, StallTest.times)
        assertFalse(StallTest.take(Long.MAX_VALUE))
    }

    @Test fun encoderKeysSetAndClear() {
        call("encoderKeys", "keys" to JSONObject().put("priority", 1), "media3_rate" to true)
        assertEquals(1, EncoderTuning.testKeys!!.getInt("priority"))
        assertTrue(DefaultEncoderFactory.klippKeepOperatingRate)

        // Omitting the flag keeps the current rate setting.
        assertEquals("none media3_rate=true", call("encoderKeys", "keys" to JSONObject.NULL))
        assertNull(EncoderTuning.testKeys)

        assertEquals("none media3_rate=false", call("encoderKeys", "media3_rate" to false))
        assertFalse(DefaultEncoderFactory.klippKeepOperatingRate)
    }

    @Test fun failuresAreRefusedWhenLatchIsDisabled() {
        preservingFailures {
            latch(false) {
                assertFails("only in the test build") { call("exportLatch", "op" to "fail_encode") }
                assertFails("only in the test build") { call("exportLatch", "op" to "deny_start") }
                assertFails("only in the test build") { call("exportLatch", "op" to "timeout") }
            }
            latch(true) {
                assertFalse(ExportTestPoints.takeFailure(100))
                assertFalse(ExportTestPoints.takeRefusal())
            }
        }
    }

    @Test fun enabledFailuresFireOnce() {
        preservingFailures {
            latch(true) {
                call("exportLatch", "op" to "fail_encode")
                assertFalse(ExportTestPoints.takeFailure(4))
                assertTrue(ExportTestPoints.takeFailure(5))
                assertFalse(ExportTestPoints.takeFailure(100))

                call("exportLatch", "op" to "deny_start")
                assertTrue(ExportTestPoints.takeRefusal())
                assertFalse(ExportTestPoints.takeRefusal())
            }
        }
    }

    @Test fun timeoutWithoutServiceFails() = latch(true) {
        assertFails("no export service running") { call("exportLatch", "op" to "timeout") }
    }

    @Test fun holdStartAndStop() {
        call("exportLatch", "op" to "hold_start", "ms" to 70L, "reads" to 3)
        assertEquals(70L, VideoStill.holdStartForTest)
        assertEquals(3, VideoStill.holdStartReads.get())
        call("exportLatch", "op" to "hold_stop", "ms" to -5L)
        assertEquals(0L, VideoStill.holdStopForTest)
        assertEquals(1, VideoStill.holdStopReads.get())
    }

    @Test fun holdShortWait() {
        call("exportLatch", "op" to "hold_short_wait")
        assertEquals(40L to 1, FrameHolds.shortWaitForTest)
        call("exportLatch", "op" to "hold_short_wait", "ms" to 9L, "tries" to 4)
        assertEquals(9L to 4, FrameHolds.shortWaitForTest)
        call("exportLatch", "op" to "hold_short_wait", "on" to false)
        assertNull(FrameHolds.shortWaitForTest)
    }

    @Test fun hdrEncoderSwitch() {
        call("exportLatch", "op" to "no_hdr_encoder")
        assertTrue(KlippHdrOutput.noHdrEncoderForTest)
        call("exportLatch", "op" to "no_hdr_encoder", "on" to false)
        assertFalse(KlippHdrOutput.noHdrEncoderForTest)
    }

    private fun preservingLatch(block: () -> Unit) {
        val fields = listOf("state", "gate", "holdSeconds", "at").map {
            ExportLatch::class.java.getDeclaredField(it).apply { isAccessible = true }
        }
        val old = fields.map { it.get(null) }
        try {
            latch(true, block)
        } finally {
            fields.zip(old).forEach { (field, value) -> field.set(null, value) }
        }
    }

    private fun op(name: String, vararg args: Pair<String, Any?>) =
        call("exportLatch", "op" to name, *args)

    @Test fun exportLatchStatusReportsState() = preservingLatch {
        assertEquals(ExportLatch.state, op("status"))
        assertEquals("armed", op("arm", "seconds" to 1))
        assertEquals("copy", ExportLatch.at)
        assertEquals("armed", op("status"))
    }

    @Test fun exportLatchReleaseIsConsumedAtCopy() = preservingLatch {
        assertEquals("armed", op("arm", "seconds" to 1, "at" to "copy"))
        assertEquals("armed", op("release"))
        ExportLatch.atPublished()
        assertEquals("armed", op("status"))
        ExportLatch.atCopy(123)
        assertEquals("released", op("status"))
        ExportLatch.atCopy(456)
        assertEquals("released", op("status"))
    }

    @Test fun exportLatchReleaseIsConsumedAtPublished() = preservingLatch {
        assertEquals("armed", op("arm", "seconds" to 1, "at" to "published"))
        assertEquals("armed", op("release"))
        ExportLatch.atCopy(123)
        assertEquals("armed", op("status"))
        ExportLatch.atPublished()
        assertEquals("released", op("status"))
    }

    @Test fun exportLatchRejectsInvalidAtWithoutChangingState() = preservingLatch {
        op("arm", "seconds" to 1, "at" to "published")
        assertFails("at is copy or published") { op("arm", "at" to "nowhere") }
        assertEquals("armed", ExportLatch.state)
        assertEquals("published", ExportLatch.at)
    }

    @Test fun exportLatchCannotArmWhenDisabled() = preservingLatch {
        val state = ExportLatch.state
        val at = ExportLatch.at
        latch(false) {
            assertFails("only in the test build") { op("arm", "at" to "published") }
            assertEquals(state, op("status"))
            assertEquals(at, ExportLatch.at)
        }
    }

    @Test fun exportLatchRejectsUnknownOp() = preservingLatch {
        val state = ExportLatch.state
        assertFails("op is arm, release, status") { op("unknown") }
        assertEquals(state, ExportLatch.state)
    }

    @Test fun exportLatchSetsStallCancel() {
        val old = androidx.media3.transformer.KlippCancel.stallForTest
        try {
            assertEquals(
                "the next cancelled export's release takes 25 ms more",
                op("stall_cancel", "ms" to 25L),
            )
            assertEquals(25L, androidx.media3.transformer.KlippCancel.stallForTest)
            op("stall_cancel")
            assertEquals(0L, androidx.media3.transformer.KlippCancel.stallForTest)
        } finally {
            androidx.media3.transformer.KlippCancel.stallForTest = old
        }
    }

    @Test fun exportLatchTogglesGrabHolds() {
        val old = FrameHolds.grabberForTest
        try {
            assertEquals("freeze frames from the frame grabber: true", op("grab_holds"))
            assertTrue(FrameHolds.grabberForTest)
            assertEquals("freeze frames from the frame grabber: false", op("grab_holds", "on" to false))
            assertFalse(FrameHolds.grabberForTest)
        } finally {
            FrameHolds.grabberForTest = old
        }
    }

    @Test fun exportLatchTogglesFailFirstHoldRead() {
        val old = FrameHolds.failFirstReadForTest
        val prefix = "every freeze frame's first read is skipped (no job, a simulated missing result): "
        try {
            assertEquals(prefix + "true", op("fail_first_hold_read"))
            assertTrue(FrameHolds.failFirstReadForTest)
            assertEquals(prefix + "false", op("fail_first_hold_read", "on" to false))
            assertFalse(FrameHolds.failFirstReadForTest)
        } finally {
            FrameHolds.failFirstReadForTest = old
        }
    }

    @Test fun exportLatchTogglesCancelFails() {
        val old = VideoStill.cancelFailsForTest
        try {
            assertEquals("chain reads' cancel reported failed: true", op("cancel_fails"))
            assertTrue(VideoStill.cancelFailsForTest)
            assertEquals("chain reads' cancel reported failed: false", op("cancel_fails", "on" to false))
            assertFalse(VideoStill.cancelFailsForTest)
        } finally {
            VideoStill.cancelFailsForTest = old
        }
    }

    @Test fun exportLatchRearmedDuringCancellationHoldsTheNextPublication() = preservingLatch {
        ExportLatch.arm(5)
        ExportLatch.atCopy(10) {
            assertEquals("held 10", ExportLatch.state)
            ExportLatch.atCopy(11) { error("second copy took the hold") }
            ExportLatch.arm(5, "published")
            true
        }
        assertEquals("armed", ExportLatch.state)
        assertEquals("published", ExportLatch.at)
        val worker = java.util.concurrent.FutureTask<Unit> { ExportLatch.atPublished() }
        val thread = Thread(worker, "test-held-publication")
        thread.start()
        try {
            K75MediaPlatform.until("publication held") { ExportLatch.state == "held published" }
        } finally {
            ExportLatch.release()
            thread.join(5000)
            assertFalse(thread.isAlive)
        }
        worker.get()
        assertEquals("released", ExportLatch.state)
    }

    @Test fun exportLatchInterruptDoesNotLeaveADeadGate() = preservingLatch {
        ExportLatch.arm(5)
        val worker = java.util.concurrent.FutureTask<Unit> {
            Thread.currentThread().interrupt()
            try {
                ExportLatch.atCopy(5)
                error("interruption lost")
            } catch (_: InterruptedException) {
                assertEquals("interrupted", ExportLatch.state)
            }
        }
        val thread = Thread(worker, "test-interrupted-copy")
        thread.start()
        try { worker.get(5, java.util.concurrent.TimeUnit.SECONDS) }
        finally { ExportLatch.release(); thread.join(5000) }
        assertFalse(thread.isAlive)
        ExportLatch.arm(5)
        ExportLatch.atCopy(6) { true }
        assertEquals("cancelled", ExportLatch.state)
    }

    @Test fun exportLatchTimeoutIsConsumedOnce() = preservingLatch {
        ExportLatch.arm(1)
        var polls = 0
        ExportLatch.atCopy(9) { polls++; false }
        assertTrue(polls > 0)
        assertEquals("timed out", ExportLatch.state)
        ExportLatch.release()
        ExportLatch.atCopy(10) { error("consumed hold") }
        assertEquals("timed out", ExportLatch.state)
    }

    @Test fun disabledHooksDoNotConsumePendingFailures() = preservingFailures {
        ExportTestPoints.refuseNextStart()
        ExportTestPoints.failNextEncode()
        latch(false) {
            assertFalse(ExportTestPoints.takeRefusal())
            assertFalse(ExportTestPoints.takeFailure(99))
        }
        assertTrue(ExportTestPoints.takeRefusal())
        assertTrue(ExportTestPoints.takeFailure(99))
    }
}
