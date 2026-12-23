package se.gendut.klipp

import androidx.compose.runtime.BroadcastFrameClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Test

class CutPlusTest {
    @Test fun thePlusFadesAndIsTheSameThroughAnEdit() {
        val clock = BroadcastFrameClock()
        val scope = CoroutineScope(Dispatchers.Unconfined + clock)
        var ms = 0L
        fun run(n: Int) = repeat(n) { ms += 16; clock.sendFrame(ms * 1_000_000) }
        val f = PlusFades()
        val a = PlusCut(1, 2, 0, 5f); val b = PlusCut(2, 3, 0, 9f)
        f.update(mapOf(a to true, b to true), scope)
        assertEquals("there from the start", 1f, f.alpha(a), 0f)
        // the clip beside a is split: a new id, a new time for b's left clip – neither + blinks, not even for a frame
        val b2 = PlusCut(7, 3, 0, 9f); val new = PlusCut(2, 7, 0, 7f)
        assertEquals("before the update", 1f, f.alpha(b2), 0f)
        f.update(mapOf(a to true, new to true, b2 to true), scope)
        assertEquals(1f, f.alpha(b2), 0f)
        run(30)
        assertEquals(1f, f.alpha(new), 0f)
        // one of its clips is held: only its own + goes, and comes back softly
        f.update(mapOf(a to false, new to true, b2 to true), scope); run(3)
        assert(f.alpha(a) in 0.01f..0.99f); assertEquals(1f, f.alpha(b2), 0f)
        run(20); assertEquals(0f, f.alpha(a), 0f)
        f.update(mapOf(a to true, new to true, b2 to true), scope); run(4)
        assert(f.alpha(a) in 0.01f..0.99f); run(30); assertEquals(1f, f.alpha(a), 0f)
        scope.cancel()
    }
}
