package se.gendut.klipp

import org.junit.Assert.*
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35])
class CaptionTrackActionsTest {
    @Test fun nextThenPreviousAndLastTrack() {
        val tracks = listOf(7L, 3L, 11L)
        assertEquals(3L, captionTrackAfterRemoval(tracks, 7L, setOf(7L)))
        assertEquals(11L, captionTrackAfterRemoval(tracks, 3L, setOf(3L)))
        assertEquals(3L, captionTrackAfterRemoval(tracks, 11L, setOf(11L)))
        assertEquals(7L, captionTrackAfterRemoval(tracks, 7L, setOf(11L)))
        assertEquals(11L, captionTrackAfterRemoval(tracks, 7L, setOf(7L, 3L)))
        assertNull(captionTrackAfterRemoval(listOf(7L), 7L, setOf(7L)))
        assertNull(captionTrackAfterRemoval(tracks, null, setOf(7L)))
    }

    @Test fun duplicateNeedsAnEntireGapOnItsOwnTrackWithinProject() {
        val state = EditorState(emptyList())
        val c = UiCaption(1, 0f, 1f, "Hej", 9L, true)
        state.captions = listOf(c)
        assertFalse(canDuplicateCaption(state, c))
        state.captions += c.copy(id = 2L, start = 1f, end = 2f, track = 10L)
        assertTrue(canDuplicateCaption(state, c))
        state.captions += c.copy(id = 3L, start = 2f, end = 3f)
        assertTrue(canDuplicateCaption(state, c))
        state.captions += c.copy(id = 4L, start = 1.96f, end = 2f)
        assertFalse(canDuplicateCaption(state, c))
    }
}
