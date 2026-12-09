package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import se.gendut.klipp.engine.SpeechDuck

class SpeechDuckTest {
    @Test fun wordsCloseTogetherAreOneStretch() {
        val r = SpeechDuck.regions(listOf(1.0 to 1.3, 1.5 to 1.9, 2.2 to 2.6, 6.0 to 6.4))
        assertEquals(2, r.size)
        assertEquals(1.0 - SpeechDuck.PRE, r[0].first, 1e-9)
        assertEquals(2.6 + SpeechDuck.POST, r[0].second, 1e-9)
    }

    @Test fun musicGoesDownUnderTheWordsAndBackAfter() {
        val k = SpeechDuck.keys(listOf(2.0 to 4.0), 0.0, 10.0, -3.0, -12.0)
        assertEquals(listOf(2.0 - SpeechDuck.FADE to -3.0, 2.0 to -15.0, 4.0 to -15.0, 4.0 + SpeechDuck.FADE to -3.0), k)
    }

    @Test fun aFadeCutByTheClipStartsAtTheRightLevel() {
        val k = SpeechDuck.keys(listOf(0.1 to 2.0), 0.0, 10.0, 0.0, -10.0)
        assertEquals(0.0, k.first().first, 1e-9)
        assertTrue(k.first().second < 0.0 && k.first().second > -10.0)
    }

    /**
     * The alpha.15 review's F27: a word is speech by where it is heard – the track and clip each word carries, now that
     * the engine keeps every source's words. The music track's own words (a lyric video's captions gave the music a
     * transcript) are never speech, whatever plays under them; the dialogue's words under the music all count.
     */
    @Test fun theMusicTracksOwnWordsAreNeverSpeechAndTheDialogueUnderItAlwaysIs() {
        // A1 (0) the music with its sung words, A2 (1) the dialogue, at the same times – words starting together too
        val heard = listOf(
            SpeechDuck.HeardWord(1.0, 1.5, track = 0, clip = 1), SpeechDuck.HeardWord(1.0, 1.4, track = 1, clip = 7),
            SpeechDuck.HeardWord(2.0, 2.5, track = 1, clip = 7), SpeechDuck.HeardWord(8.0, 8.5, track = 0, clip = 2),
        )
        val w = SpeechDuck.duckWords(heard, music = 0, plays = { true }, enabled = { true })
        assertEquals(listOf(1.0 to 1.4, 2.0 to 2.5), w)
        // with the music on A2, A1's words are the speech
        assertEquals(listOf(1.0 to 1.5, 8.0 to 8.5), SpeechDuck.duckWords(heard, music = 1, plays = { true }, enabled = { true }))
    }

    /**
     * Only words heard as playback plays them count (CompositionBuilder.trackPlays): not a muted track's, not those of a
     * track left out by another's solo, not a turned-off clip's, not a reversed clip's (no words to make room for).
     */
    @Test fun onlyWordsOfTracksThatPlayAndClipsThatAreOnCount() {
        fun clip(id: Long, on: Boolean = true) = se.gendut.klipp.engine.ClipSnap(id, id, "c$id", 0.0, 10.0, 0.0, 1.0, null, enabled = on)
        fun track(id: Long, c: se.gendut.klipp.engine.ClipSnap, muted: Boolean = false, solo: Boolean = false) =
            se.gendut.klipp.engine.TrackSnap(id, "A$id", false, muted, listOf(c), solo = solo)
        // A1 music (clip 1), A2 speaker one (clip 2), A3 speaker two (clip 3): one word each at 1 s, and A3 reversed at 3 s
        val heard = listOf(
            SpeechDuck.HeardWord(1.0, 1.4, 0, 1), SpeechDuck.HeardWord(1.0, 1.4, 1, 2), SpeechDuck.HeardWord(1.0, 1.4, 2, 3),
            SpeechDuck.HeardWord(3.0, 3.4, 2, 3, reversed = true),
        )
        fun q(a2Muted: Boolean = false, a3Solo: Boolean = false, a3On: Boolean = true) = se.gendut.klipp.engine.SequenceSnap(1920, 1080, 10.0, emptyList(),
            listOf(track(1, clip(1)), track(2, clip(2), muted = a2Muted), track(3, clip(3, a3On), solo = a3Solo)))
        // both speakers (the same time, two sources: both kept), never the music, never the reversed word
        assertEquals(listOf(1.0 to 1.4, 1.0 to 1.4), SpeechDuck.duckWords(heard, q(), music = 0))
        // A2 muted: only A3
        assertEquals(1, SpeechDuck.duckWords(heard, q(a2Muted = true), music = 0).size)
        // A3 solo: A2 is left out, A3 counts
        assertEquals(1, SpeechDuck.duckWords(heard, q(a3Solo = true), music = 0).size)
        // A3's clip off and A2 muted: nothing to duck for
        assertEquals(emptyList<Pair<Double, Double>>(), SpeechDuck.duckWords(heard, q(a2Muted = true, a3On = false), music = 0))
    }

    /** A narration made in the app has no transcript: its clip counts as spoken, start to end – a sound effect doesn't. */
    @Test fun aVoiceMadeInTheAppCountsAsSpokenWithoutATranscript() {
        // (item, start, end) beside the music: the camera's sound (transcribed), a text read aloud, a whoosh
        val clips = listOf(Triple(1L, 0.0, 8.0), Triple(7L, 8.2, 10.2), Triple(9L, 5.0, 5.6))
        val voices = SpeechDuck.voices(clips, transcribed = setOf(1L)) { it == 7L }
        assertEquals(listOf(8.2 to 10.2), voices)
        // with the words it gives one more stretch for the music to go down under
        val r = SpeechDuck.regions(listOf(1.0 to 1.3, 1.5 to 1.9) + voices)
        assertEquals(2, r.size)
        assertEquals(8.2 - SpeechDuck.PRE, r[1].first, 1e-9)
        assertEquals(10.2 + SpeechDuck.POST, r[1].second, 1e-9)
        // a voice-over that was transcribed goes by its words, like everything else
        assertEquals(emptyList<Pair<Double, Double>>(), SpeechDuck.voices(clips, transcribed = setOf(1L, 7L)) { it == 7L })
    }

    /** Ducking again starts from the level between the words, not from where the last run left the music. */
    @Test fun duckingAgainDoesNotLowerTheMusicFurther() {
        val first = SpeechDuck.keys(listOf(2.0 to 4.0), 0.0, 10.0, SpeechDuck.baseLevel(-20.0, emptyList()), -12.0)
        assertEquals(-32.0, first.minOf { it.second }, 1e-9)
        // the clip now reports the level it is at (down), and has the first run's keys
        val again = SpeechDuck.keys(listOf(2.0 to 4.0), 0.0, 10.0, SpeechDuck.baseLevel(-32.0, first.map { it.second }), -12.0)
        assertEquals(first, again)
    }
}
