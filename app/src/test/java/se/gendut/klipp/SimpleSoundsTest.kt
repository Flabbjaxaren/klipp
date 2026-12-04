package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Simple mode's Sounds switches (SimpleSounds.kt): which tracks are ducked, which sounds fade out at the film's end,
 * and a sound's own fade not blocking its edge in the strip.
 *
 * The prototype timeline: the film's picture is 0–30 s; A1 (row 3) holds 7 and 8, A2 (row 4) 9 and 10 (22–30 s),
 * A3 (row 5) the music, 11 (1–29 s).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SimpleSoundsTest {
    private fun simple() = EditorState().apply { switchMode(true) }
    private fun EditorState.clip(id: Long) = clips.first { it.id == id }

    @Test fun onlyTracksOfAddedSoundsAreDucked() {
        val st = simple()
        assertEquals(listOf(0, 1, 2), SimpleSounds.soundTracks(st))
        // 7 is clip 1's own sound: A1 holds speech, so it isn't lowered
        st.commit(st.clips.map { if (it.id == 1L || it.id == 7L) it.copy(link = 100L) else it })
        assertEquals(listOf(1, 2), SimpleSounds.soundTracks(st))
        assertFalse(SimpleSounds.ducked(st))
        // the curve the ducking drew: ducked
        val curve = listOf(UiKf(5f, 0L, "Linear", listOf(-12.0)), UiKf(7f, 48000L, "Linear", listOf(0.0)))
        st.clipLevels = mapOf(11L to ClipLevel(0f, curve))
        st.duckMarks = mapOf(11L to DuckMark(0.0, DuckMark.keysOf(curve)))
        assertTrue(SimpleSounds.ducked(st))
    }

    /** A volume curve drawn by hand is not ducking: the switch shows off, and its Off leaves the curve alone. */
    @Test fun aHandDrawnVolumeCurveIsNotDucking() {
        val st = simple()
        val fadeIn = listOf(UiKf(1f, 0L, "Linear", listOf(-60.0)), UiKf(3f, 96000L, "Linear", listOf(0.0)))
        st.clipLevels = mapOf(11L to ClipLevel(0f, fadeIn))
        assertFalse(SimpleSounds.ducked(st))
        // the ducking's curve, then edited by hand: no longer the ducking's
        val ducked = listOf(UiKf(5f, 0L, "Linear", listOf(-12.0)), UiKf(7f, 48000L, "Linear", listOf(0.0)))
        st.duckMarks = mapOf(11L to DuckMark(0.0, DuckMark.keysOf(ducked)))
        st.clipLevels = mapOf(11L to ClipLevel(0f, ducked.map { if (it.mt == 48000L) it.copy(v = listOf(-3.0)) else it }))
        assertFalse(SimpleSounds.ducked(st))
        // the marks are saved with the project
        assertEquals(st.duckMarks, DuckMark.fromJson(DuckMark.toJson(st.duckMarks)))
    }

    @Test fun theSoundsPlayingAtTheEndFadeOut() {
        val st = simple()
        assertEquals(30f, SimpleSounds.filmEnd(st))
        // the ambience ends with the film; the music stops a second before it
        assertEquals(listOf(10L), SimpleSounds.atEnd(st).map { it.id })
        st.commit(st.clips.map { if (it.id == 11L) it.copy(length = 32f) else it })
        assertEquals(listOf(10L, 11L), SimpleSounds.atEnd(st).map { it.id })
        assertFalse(SimpleSounds.fadedAtEnd(st))
        st.transitions = listOf(UiTransition(1, 4, 28f, 30f, anchor = 1, from = 10L, to = null))
        assertFalse("the music doesn't fade yet", SimpleSounds.fadedAtEnd(st))
        st.transitions = st.transitions + UiTransition(2, 5, 31f, 33f, anchor = 1, from = 11L, to = null)
        assertTrue(SimpleSounds.fadedAtEnd(st))
    }

    @Test fun aSoundsOwnFadeDoesNotBlockItsEdge() {
        val st = simple()
        st.transitions = listOf(UiTransition(1, 4, 28f, 30f, anchor = 1, from = 10L, to = null), UiTransition(2, 4, 22f, 23f, anchor = -1, from = null, to = 10L))
        assertNull(SimpleStripModel.block(st, st.clip(10), false))
        assertNull(SimpleStripModel.block(st, st.clip(10), true))
        assertNull(SimpleStripModel.moveBlock(st, st.clip(10)))
        // a crossfade joining two sounds on their row still does (a trim would part them – SimpleStripTest)
        st.commit(st.clips.map { if (it.id == 10L) it.copy(start = 13f) else it })
        st.transitions = listOf(UiTransition(3, 4, 12.5f, 13.5f, from = 9L, to = 10L))
        assertEquals(SimpleStripModel.Block.TRANSITION, SimpleStripModel.block(st, st.clip(9), false))
    }

    /**
     * The ducking switch's one message says which sounds kept their own volume curve (drawn by hand): that was a message
     * of the controller's that the switch's own replaced at once – on the phone it was never seen (test build 381).
     */
    @Test fun theDuckMessageNamesSoundsLeftWithTheirOwnCurve() {
        val done = Str.t(R.string.simple_duck_done)
        val keptOne = Str.p(R.plurals.projectcontroller_duck_kept_own, 1, 1)
        assertEquals(done, SimpleSounds.duckMessage(on = true, lowered = 2, kept = 0))
        assertEquals("$done · $keptOne", SimpleSounds.duckMessage(on = true, lowered = 1, kept = 1))
        // nothing lowered – every sound has a curve of its own: not "the sounds are lowered"
        assertEquals(keptOne, SimpleSounds.duckMessage(on = true, lowered = 0, kept = 1))
        assertEquals(Str.t(R.string.simple_duck_off), SimpleSounds.duckMessage(on = false, lowered = 0, kept = 3))
    }
}
