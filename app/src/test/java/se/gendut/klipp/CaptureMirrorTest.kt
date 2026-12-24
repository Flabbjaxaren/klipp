package se.gendut.klipp

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** F0928/E-6: the selection's outline went for 70 ms while the monitor's picture was copied for a blend mode. */
class CaptureMirrorTest {
    private class Log {
        val steps = mutableListOf<String>()
        var hidden = false
        var mirror = false
        /** The overlay was out of sight at some moment: hidden with no mirror up. */
        var unseen = false
        fun check() { if (hidden && !mirror) unseen = true }
    }

    private suspend fun <T> run(log: Log, opens: Boolean, take: suspend () -> T): T = CaptureMirror.veiled(
        open = { if (opens) { log.mirror = true; log.steps += "open"; "mirror" } else { log.steps += "none"; null } },
        hide = { log.hidden = it; log.steps += if (it) "hide" else "show"; log.check() },
        close = { log.steps += "close"; log.mirror = false; log.check() },
        take = { log.steps += "copy"; log.check(); take() },
    )

    @Test fun theOverlayIsInSightWhileTheCopyIsTaken() = runBlocking {
        val log = Log()
        assertEquals(7, run(log, opens = true) { 7 })
        assertEquals(listOf("open", "hide", "copy", "show", "close"), log.steps)
        assertFalse(log.unseen)
        assertFalse(log.hidden)
        assertFalse(log.mirror)
    }

    @Test fun noMirrorStillKeepsTheOverlayOutOfTheCopy() = runBlocking {
        // (no ghost: hidden as before when no window could be shown)
        val log = Log()
        assertEquals(null, run(log, opens = false) { null })
        assertEquals(listOf("none", "hide", "copy", "show"), log.steps)
        assertFalse(log.hidden)
    }

    @Test fun aFailedOpenIsNoMirror() = runBlocking {
        val steps = mutableListOf<String>()
        val got = CaptureMirror.veiled<String, Int>(open = { error("no window") }, hide = { steps += "hide$it" }, close = { steps += "close" }) { 3 }
        assertEquals(3, got)
        assertEquals(listOf("hidetrue", "hidefalse"), steps)
    }

    @Test fun aFailedOrCancelledCopyShowsTheOverlayBeforeTheMirrorGoes() = runBlocking {
        val log = Log()
        runCatching { run<Int>(log, opens = true) { error("copy failed") } }
        assertEquals(listOf("open", "hide", "copy", "show", "close"), log.steps)
        assertFalse(log.unseen)

        val cancelled = Log()
        val gate = CompletableDeferred<Unit>()
        val job = async { run(cancelled, opens = true) { gate.await(); 1 } }
        yield()
        job.cancel()
        assertTrue(runCatching { job.await() }.exceptionOrNull() is CancellationException)
        assertEquals(listOf("open", "hide", "copy", "show", "close"), cancelled.steps)
        assertFalse(cancelled.unseen)
        assertFalse(cancelled.mirror)
    }

    @Test fun aMirrorStandsSomeFramesBeforeTheOverlayGoes() {
        val s = CaptureMirror.Shown()
        // not drawn yet: never
        assertFalse(s.done(0, false))
        var t = 0L
        var frames = 0
        while (!s.done(t, true)) { t += 8; frames++ }
        assertTrue(frames >= CaptureMirror.SHOWN_FRAMES)
        assertTrue(t >= CaptureMirror.SHOWN_MS)
        // a slow screen: the frames alone are not enough
        val slow = CaptureMirror.Shown()
        assertFalse((0..CaptureMirror.SHOWN_FRAMES).map { slow.done(it.toLong(), true) }.any { it })
        // undrawn again (moved): counted from the start
        val moved = CaptureMirror.Shown()
        repeat(CaptureMirror.SHOWN_FRAMES) { moved.done(it * 20L, true) }
        assertFalse(moved.done(100, false))
        assertFalse(moved.done(120, true))
    }

    @Test fun aMirrorOffItsPlaceIsMoved() {
        assertEquals(0 to 0, CaptureMirror.correction(100 to 200, 100 to 200))
        assertEquals(0 to 0, CaptureMirror.correction(100 to 200, 101 to 199))
        // (a panel counted from below the status bar)
        assertEquals(0 to -96, CaptureMirror.correction(100 to 200, 100 to 296))
        assertEquals(-40 to 0, CaptureMirror.correction(0 to 0, 40 to 0))
    }
}
