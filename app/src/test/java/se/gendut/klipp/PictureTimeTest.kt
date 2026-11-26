package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The titles over the picture are drawn for the picture's time: when the playhead is moved while paused, the picture is
 * the old place's until it has caught up – kept from the very write of the playhead (a frame later, a title of the new
 * place showed over the old picture).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PictureTimeTest {
    @Test fun movingThePausedPlayheadKeepsThePicturesTime() {
        val st = EditorState().apply { playhead = 3.5f; pictureAt = null }
        st.playhead = 3.4f
        assertEquals(3.5f, st.pictureAt)
        // further moves: still the picture's (the scrub preview and the player tell when it has caught up)
        st.playhead = 3.2f
        assertEquals(3.5f, st.pictureAt)
    }

    @Test fun notWhilePlayingOrAlreadyScrubbing() {
        val st = EditorState().apply { playhead = 1f; pictureAt = null }
        st.playing = true
        st.playhead = 1.04f
        assertNull(st.pictureAt)
        st.playing = false
        st.scrubbing = true
        st.playhead = 2f
        assertNull(st.pictureAt)
        // the same place written again: nothing
        st.scrubbing = false
        st.playhead = 2f
        assertNull(st.pictureAt)
    }
}
