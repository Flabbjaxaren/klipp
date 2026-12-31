package se.gendut.klipp

import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import se.gendut.klipp.engine.SpeechAudio
import se.gendut.klipp.engine.WordAligner

/** Weak consonants, stop releases, neighbours and background noise at word edges. */
class K90pSpeechReleaseTest {
    private data class Hiss(val from: Double, val to: Double, val amp: Float)

    /** Faint white noise, 500 Hz "vowels" and treble-heavy (differenced) noise as consonants. */
    private fun sound(tones: List<Pair<Double, Double>>, vararg hiss: Hiss): FloatArray {
        val bg = Random(7)
        val cons = Random(11)
        var previous = 0f
        return FloatArray(2 * SpeechAudio.RATE) { i ->
            val t = i / SpeechAudio.RATE.toDouble()
            var x = (bg.nextFloat() - 0.5f) * 0.002f
            if (tones.any { t >= it.first && t < it.second }) x += (0.3 * sin(2 * PI * 500 * t)).toFloat()
            val u = cons.nextFloat() - 0.5f
            for (h in hiss) if (t >= h.from && t < h.to) x += (u - previous) * h.amp
            previous = u
            x
        }
    }

    private fun refine(pcm: FloatArray, vararg w: Pair<Double, Double>) =
        WordAligner.Level(pcm).refine(w.toList()).map { it!! }

    private val vowel = listOf(0.4 to 0.6)

    @Test fun aQuietSBeforeAndAfterTheVowelBelongsToTheWord() {
        val plain = refine(sound(vowel), 0.45 to 0.55).single()
        assertEquals(0.4, plain.first, 0.02)
        assertEquals(0.6, plain.second, 0.02)
        val s = refine(sound(vowel, Hiss(0.28, 0.4, 0.002f), Hiss(0.6, 0.72, 0.002f)), 0.45 to 0.55).single()
        assertEquals(0.28, s.first, 0.025)
        assertEquals(0.72, s.second, 0.025)
    }

    @Test fun aClearReleaseGoesToTheWordOnlyWhenItIsNearerThanTheNextOne() {
        val t = Hiss(0.68, 0.71, 0.02f)
        val far = refine(sound(vowel + (1.0 to 1.2), t), 0.45 to 0.55, 1.05 to 1.15)
        assertEquals(0.71, far[0].second, 0.025)
        assertEquals(1.0, far[1].first, 0.025)
        val near = refine(sound(vowel + (0.73 to 0.93), t), 0.45 to 0.55, 0.78 to 0.88)
        assertEquals(0.6, near[0].second, 0.02)
        assertTrue("$near", near[0].second <= near[1].first)
    }

    @Test fun aFaintReleaseAfterAClosureIsFoundButNotRightBeforeTheNextWord() {
        val t = Hiss(0.70, 0.76, 0.00095f)
        assertEquals(0.76, refine(sound(vowel, t), 0.45 to 0.55).single().second, 0.04)
        val near = refine(sound(vowel + (0.8 to 1.0), t), 0.45 to 0.55, 0.85 to 0.95)
        assertEquals(0.6, near[0].second, 0.02)
        assertEquals(0.8, near[1].first, 0.02)
    }

    @Test fun aFaintTailWithoutAClosureIsNotARelease() {
        val r = refine(sound(vowel, Hiss(0.6, 0.75, 0.00085f)), 0.45 to 0.55).single()
        assertEquals(0.6, r.second, 0.025)
    }

    @Test fun noiseThatStartsAfterAPauseAndGoesOnIsNotPartOfTheWord() {
        val r = refine(sound(vowel, Hiss(0.75, 2.0, 0.002f)), 0.45 to 0.55).single()
        assertEquals(0.4, r.first, 0.02)
        assertEquals(0.6, r.second, 0.02)
    }

    @Test fun wordsTenMillisecondsApartDoNotTakeEachOthersSound() {
        val r = refine(sound(listOf(0.4 to 0.6, 0.61 to 0.8)), 0.45 to 0.59, 0.62 to 0.75)
        assertEquals(0.6, r[0].second, 0.011)
        assertEquals(0.61, r[1].first, 0.011)
        assertTrue("$r", r[0].second <= r[1].first)
    }

    @Test fun wordsAlmostAtTheEdgesOfTheSoundKeepTheirRealEdges() {
        val r = refine(sound(listOf(0.03 to 0.3, 1.7 to 1.97)), 0.1 to 0.25, 1.75 to 1.9)
        assertEquals(0.03, r[0].first, 0.011)
        assertEquals(1.97, r[1].second, 0.011)
    }
    // Cirka 5 dB över bakgrunden i diskanten (uppskattat): över pooled tröskeln, under den starka.
    private val murmur = 0.0016f
    private val middle = listOf(0.8 to 1.0)

    private fun edges(vararg hiss: Hiss) = refine(sound(middle, *hiss), 0.85 to 0.95).single()

    @Test fun shortWeakNoiseIsAboveThePooledThreshold() { // kontroll: utan den bevisar nästa test inget
        val plain = edges()
        val before = edges(Hiss(0.6, 0.8, murmur))
        val behind = edges(Hiss(1.0, 1.2, murmur))
        assertTrue("före: $before", before.first < plain.first - 0.15)
        assertTrue("efter: $behind", behind.second > plain.second + 0.15)
    }

    @Test fun longWeakNoiseStaysOutsideTheWord() {
        val plain = edges()
        val before = edges(Hiss(0.35, 0.8, murmur))
        val behind = edges(Hiss(1.0, 1.45, murmur))
        assertEquals("före", plain.first, before.first, 0.011)
        assertEquals("efter", plain.second, behind.second, 0.011)
    }

    @Test fun leadAndTailShorterThanThePoolStayInsideTheAudio() {
        for (gap in listOf(0.0, 0.005, 0.01, 0.015)) {
            val head = refine(sound(listOf(gap to 0.2), Hiss(0.0, gap, murmur)), 0.05 to 0.15).single()
            assertTrue("början $gap: $head", head.first >= 0.0 && head.first <= gap + 0.011)
            assertEquals("slut efter början $gap", 0.2, head.second, 0.025)

            val end = 2.0 - gap
            val tail = refine(sound(listOf(1.8 to end), Hiss(end, 2.0, murmur)), 1.85 to 1.95).single()
            assertEquals("början före slut $gap", 1.8, tail.first, 0.025)
            assertTrue("slut $gap: $tail", tail.second <= 2.0 && tail.second >= end - 0.011)
        }
    }
}
