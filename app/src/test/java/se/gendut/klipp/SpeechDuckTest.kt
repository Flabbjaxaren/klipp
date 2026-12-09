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

    @Test fun lyricsInTheMusicAreNotSpeech() {
        // words only where another track plays count
        val w = SpeechDuck.speechOnly(listOf(1.0 to 1.5, 8.0 to 8.5), listOf(0.0 to 5.0))
        assertEquals(listOf(1.0 to 1.5), w)
    }

    /**
     * The alpha.15 review's F27: a word is speech by the clip it was heard in – the music track's own words (a lyric video's
     * captions gave the music a transcript) were counted wherever another track made a sound under them, and the
     * dialogue's words dropped where the music track claimed the range.
     */
    @Test fun theMusicTracksOwnWordsAreNotSpeechWhateverPlaysUnderThem() {
        // (start, end, the clip it was heard in): 1 and 2 are the music's clips, 7 the dialogue's
        val heard = listOf(Triple(1.0, 1.5, 1L), Triple(2.0, 2.5, 7L), Triple(8.0, 8.5, 2L))
        val w = SpeechDuck.speechWords(heard, music = setOf(1L, 2L), others = listOf(0.0 to 10.0))
        assertEquals(listOf(2.0 to 2.5), w)
        // a word of no known clip is judged by what plays under it, as before
        assertEquals(listOf(3.0 to 3.4), SpeechDuck.speechWords(listOf(Triple(3.0, 3.4, 0L), Triple(12.0, 12.4, 0L)), emptySet(), listOf(0.0 to 10.0)))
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
