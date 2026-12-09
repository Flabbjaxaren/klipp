package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import se.gendut.klipp.engine.RenderCache

/** A pre-rendered chunk with frames missing is found (and thrown away) – it froze playback for the length of the hole. */
class ChunkHoleTest {
    private fun frames(vararg us: Long) = us.toList()
    private fun steady(n: Int, from: Long = 0, step: Long = 40_000) = (0 until n).map { from + it * step }

    @Test fun wholeChunkHasNoHole() = assertNull(RenderCache.holeIn(steady(133)))

    @Test fun theVivoChunkFirstFrameThenFourSeconds() {
        // the user's chunk 2.64–7.96 s: frame 0, then 4.00–5.28 s
        assertEquals(4_000_000L, RenderCache.holeIn(frames(0) + steady(33, 4_000_000)))
    }

    @Test fun aFileStartingLateIsAHole() = assertEquals(1_000_000L, RenderCache.holeIn(steady(50, 1_000_000)))

    @Test fun slowFramesAreNoHole() {
        // a 2 fps stretch is its own rate, not a hole – and a single dropped frame neither
        assertNull(RenderCache.holeIn(steady(10, step = 500_000)))
        assertNull(RenderCache.holeIn(steady(20) + steady(20, 20 * 40_000 + 40_000)))
    }

    /**
     * A15-F24: a file is whole only when its frame table was read, holds two frames or more, has no hole and ends where
     * its stretch ends (within two frame steps) – a table that couldn't be read, a file of one frame or one ending
     * early was kept as whole.
     */
    @Test fun onlyAFileWithAllItsFramesIsWhole() {
        val len = 4_000_000L
        val step = 40_000L
        assertTrue(RenderCache.wholeVerdict(steady(100), len, step))
        assertFalse("its table couldn't be read", RenderCache.wholeVerdict(null, len, step))
        assertFalse("no frames", RenderCache.wholeVerdict(emptyList(), len, step))
        assertFalse("one frame", RenderCache.wholeVerdict(frames(0), len, step))
        assertFalse("ends at 3.0 s of 4.0", RenderCache.wholeVerdict(steady(75), len, step))
        // the last frame lost (the encoder's end of input) is whole; 30 fps times rounded to the µs too
        assertTrue(RenderCache.wholeVerdict(steady(99), len, step))
        assertTrue(RenderCache.wholeVerdict((0 until 119).map { Math.round(it * 1e6 / 30) }, len, 33_333))
        // a stretch at its own slow rate (2 fps) ends a step before its end
        assertTrue(RenderCache.wholeVerdict(steady(8, step = 500_000), len, step))
        // its length not known (a longer file a part plays from): no check of its end
        assertTrue(RenderCache.wholeVerdict(steady(75), null, step))
    }
}
