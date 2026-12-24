package se.gendut.klipp

import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import se.gendut.klipp.engine.BackgroundWork

/** The export goes first: background jobs hear when it starts and ends, once each (plan PR 8, risk 9). */
@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35])
class BackgroundWorkTest {
    @Test fun jobsHoldWhileAnExportRunsAndResumeAfter() {
        val heard = ArrayList<Boolean>()
        BackgroundWork.listen { heard += it }
        BackgroundWork.export(true)
        assertTrue(BackgroundWork.exporting)
        // a second start (or end) is not told again
        BackgroundWork.export(true)
        BackgroundWork.export(false)
        BackgroundWork.export(false)
        assertFalse(BackgroundWork.exporting)
        assertEquals(listOf(true, false), heard)
    }

    /** F0928: proxies and caches let go of their codecs while a blend mode is tried out – told once, export or not. */
    @Test fun aBlendModeTriedOutHoldsThemToo() {
        val heard = ArrayList<Boolean>()
        BackgroundWork.listen { heard += it }
        BackgroundWork.trying(true)
        BackgroundWork.trying(true)
        assertTrue(BackgroundWork.held)
        assertFalse(BackgroundWork.exporting)
        BackgroundWork.export(true)
        BackgroundWork.trying(false)
        // (the export still runs)
        assertTrue(BackgroundWork.held)
        BackgroundWork.export(false)
        assertFalse(BackgroundWork.held)
        assertEquals(listOf(true, false), heard)
    }

    /** F0928: held from the moment the blend modes open until the trial takes over – never let go in between. */
    @Test fun openedBlendModesHoldThemUntilTheLayerIsReady() = kotlinx.coroutines.runBlocking {
        val heard = ArrayList<Boolean>()
        BackgroundWork.listen { heard += it }
        try {
            BackgroundWork.waitFor(5000) {
                assertTrue(BackgroundWork.held)
                BackgroundWork.trying(true)
            }
            assertTrue(BackgroundWork.held)
            assertEquals(listOf(true), heard)
        } finally {
            BackgroundWork.trying(false)
        }
        assertFalse(BackgroundWork.held)
        assertEquals(listOf(true, false), heard)
    }

    /** A layer that is never made ready, or a panel closed before it is, doesn't keep the proxies from being made. */
    @Test fun openedBlendModesLetThemGoAfterTheTimeOrWhenClosed() = kotlinx.coroutines.runBlocking {
        BackgroundWork.waitFor(30) { kotlinx.coroutines.awaitCancellation() }
        assertFalse(BackgroundWork.held)
        val open = kotlinx.coroutines.CompletableDeferred<Unit>()
        val panel = launch { BackgroundWork.waitFor(60_000) { open.complete(Unit); kotlinx.coroutines.awaitCancellation() } }
        open.await()
        assertTrue(BackgroundWork.held)
        panel.cancel()
        panel.join()
        assertFalse(BackgroundWork.held)
    }

    /** After a codec was taken they wait at least until playback is over: resumed under it they would take it again. */
    @Test fun aLostCodecHoldsThemUntilPlaybackIsOver() {
        val looper = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
        val wait = java.time.Duration.ofMillis(BackgroundWork.LOSS_MS + 1)
        var plays = true
        BackgroundWork.busy = { plays }
        try {
            BackgroundWork.codecLost()
            assertTrue(BackgroundWork.held)
            looper.idleFor(wait)
            assertTrue(BackgroundWork.held)
            plays = false
            looper.idleFor(wait)
            assertFalse(BackgroundWork.held)
        } finally {
            BackgroundWork.busy = { false }
        }
    }
}
