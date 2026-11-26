package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import se.gendut.klipp.engine.ClipSnap

/** Which clip of a track the scrub preview shows at a time – above all on a clip's very end. */
class PreviewClipAtTest {
    private fun clip(id: Long, start: Double, end: Double) = ClipSnap(id, 1, "c$id", start, end - start, 0.0, 1.0, null)

    /**
     * An upper track's clip ending in the middle of the film (on the cut where the clip under it changes, or anywhere):
     * the frame right after its end is the picture under it – it isn't laid over that (it was: the clip on V2 showed
     * over V1's next clip on the frame after it, paused there).
     */
    @Test fun anUpperClipIsNotShownOnTheFrameAfterItsEnd() {
        val v2 = listOf(clip(1, 30.0, 41.88))
        assertEquals(1L, previewClipAt(v2, 41.84, 50.04)?.id)
        assertNull(previewClipAt(v2, 41.88, 50.04))
        // (the playhead a Float: a hair after or before the end is the same frame)
        assertNull(previewClipAt(v2, 41.880001, 50.04))
        assertNull(previewClipAt(v2, 41.8799995, 50.04))
    }

    /** At the film's end the player stands on its last frame: the clip ending there still shows. */
    @Test fun atTheFilmsEndTheLastClipStillShows() {
        val v1 = listOf(clip(1, 0.0, 10.0), clip(2, 10.0, 50.04))
        assertEquals(2L, previewClipAt(v1, 50.04, 50.04)?.id)
        // on a cut: the next clip, never the one ending there
        assertEquals(2L, previewClipAt(v1, 10.0, 50.04)?.id)
        assertEquals(2L, previewClipAt(v1, 9.9999995, 50.04)?.id)
    }
}
