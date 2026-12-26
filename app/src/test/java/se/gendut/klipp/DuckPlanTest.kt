package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import se.gendut.klipp.engine.ClipSnap
import se.gendut.klipp.engine.FrameTime
import se.gendut.klipp.engine.KfKeys
import se.gendut.klipp.engine.Kf
import se.gendut.klipp.engine.SequenceSnap
import se.gendut.klipp.engine.SpeechDuck
import se.gendut.klipp.engine.TrackSnap

/** What a ducking lowers and leaves alone, and the volume curve each music clip gets. */
class DuckPlanTest {
    private fun clip(id: Long, on: Boolean = true, level: Double = 0.0, keys: List<Double> = emptyList()) =
        ClipSnap(id, id, "c$id", 0.0, 10.0, 0.0, 1.0, null, enabled = on, levelDb = level,
            kf = if (keys.isEmpty()) emptyMap() else mapOf(KfKeys.LEVEL to keys.mapIndexed { i, v -> key(i.toLong(), v) }))
    private fun key(t: Long, db: Double) = Kf(mt = t, t = t.toDouble(), v = listOf(db))
    private fun track(vararg c: ClipSnap, muted: Boolean = false, solo: Boolean = false, volume: Double = 0.0) =
        TrackSnap(1, "A", false, muted, c.toList(), solo = solo, volumeDb = volume)
    private fun around(vararg t: TrackSnap, keep: (ClipSnap) -> Boolean = { false }) =
        SpeechDuck.around(SequenceSnap(1920, 1080, 10.0, emptyList(), t.toList()), 0, keep)

    private val speech = listOf(2.0 to 4.0)
    private fun ticks(sec: Double) = FrameTime.ticks(sec, 25.0)

    @Test fun clipsThatAreOffAreNeitherLoweredNorKept() {
        val a = around(track(clip(1), clip(2, on = false), clip(3)), track(clip(9))) { it.id >= 2 }
        assertEquals(listOf(1L), a.music.map { it.id })
        assertEquals(listOf(3L), a.kept)
    }

    @Test fun aTrackThatIsNotHeardIsNoSpeech() {
        val music = track(clip(1))
        assertTrue(around(music, track(clip(2))).anyBeside)
        assertFalse(around(music).anyBeside)
        assertFalse(around(music, track(clip(2, on = false))).anyBeside)
        assertFalse(around(music, track(clip(2), muted = true)).anyBeside)
        assertFalse(around(music, track(clip(2), volume = -100.0)).anyBeside)
        // the music alone is soloed
        assertFalse(around(track(clip(1), solo = true), track(clip(2))).anyBeside)
    }

    @Test fun theEngineIsKeptFromListeningToTracksThatAreNotHeard() {
        val a = around(track(clip(1)), track(clip(2), clip(3, on = false), muted = true), track(clip(4)))
        assertEquals(listOf(2L), a.silent)
        assertEquals(listOf(4L), a.beside.flatMap { t -> t.clips.map { it.id } })
        // (the music's own track is never turned off, muted or not)
        assertEquals(emptyList<Long>(), around(track(clip(1), muted = true), track(clip(4))).silent)
    }

    @Test fun aTrackThatIsNotThereHasNoMusic() {
        assertTrue(SpeechDuck.around(SequenceSnap(1920, 1080, 10.0, emptyList(), listOf(track(clip(1)))), 5) { false }.music.isEmpty())
    }

    @Test fun theMusicIsLoweredFromItsOwnLevel() {
        val c = SpeechDuck.curve(clip(1, level = -3.0), null, speech, -12.0, 25.0)!!
        assertEquals(-3.0, c.base, 0.0)
        assertEquals(listOf(-3.0, -15.0, -15.0, -3.0), c.keys.map { it.second })
        assertEquals(listOf(2.0 - SpeechDuck.FADE, 2.0, 4.0, 4.0 + SpeechDuck.FADE).map(::ticks), c.keys.map { it.first })
    }

    @Test fun duckingAgainDoesNotLowerTheMusicFurther() {
        // lowered all the way through: no key is left at the level before
        val low = clip(1, level = -15.0, keys = listOf(-15.0, -15.0))
        assertEquals(-3.0, SpeechDuck.curve(low, -3.0, speech, -12.0, 25.0)!!.base, 0.0)
        // not known as ducking: the highest key is the level between the words
        assertEquals(-4.0, SpeechDuck.curve(clip(1, level = -15.0, keys = listOf(-4.0, -15.0)), null, speech, -12.0, 25.0)!!.base, 0.0)
    }

    @Test fun withNoSpeechOverItEarlierDuckingGoesAndAnythingElseStays() {
        val c = clip(1, keys = listOf(-3.0, -15.0))
        assertEquals(SpeechDuck.Curve(-3.0, emptyList()), SpeechDuck.curve(c, -3.0, emptyList(), -12.0, 25.0))
        assertNull(SpeechDuck.curve(c, null, emptyList(), -12.0, 25.0))
    }

    @Test fun theVolumeStaysWithinTheEnginesRange() {
        assertEquals(-60.0, SpeechDuck.curve(clip(1, level = -55.0), null, speech, -12.0, 25.0)!!.keys.minOf { it.second }, 0.0)
        assertEquals(15.0, SpeechDuck.curve(clip(1, level = 20.0), null, speech, -12.0, 25.0)!!.keys.maxOf { it.second }, 0.0)
    }

    @Test fun twoKeysNeverShareAFrame() {
        // at one frame per second the fades fall on the frames of the speech's own ends
        val keys = SpeechDuck.curve(clip(1), null, speech, -12.0, 1.0)!!.keys
        assertEquals(listOf(2.0, 4.0).map { FrameTime.ticks(it, 1.0) }, keys.map { it.first })
    }
}
