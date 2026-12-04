package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** A voice-over take gets a file of its own: an older take of the same second is never written over. */
class VoiceOverFileTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun aTakeAtATimeShownAgainGetsItsOwnFile() {
        val dir = tmp.newFolder("voiceover")
        val first = VoiceOverRecorder.claim(dir, "20261025_023015")
        first.writeText("the first take")
        // the clock shows the same second again (the hour that repeats when summer time ends)
        val second = VoiceOverRecorder.claim(dir, "20261025_023015")
        val third = VoiceOverRecorder.claim(dir, "20261025_023015")
        assertEquals("voiceover_20261025_023015.m4a", first.name)
        assertEquals("voiceover_20261025_023015_2.m4a", second.name)
        assertEquals("voiceover_20261025_023015_3.m4a", third.name)
        // a failed start deletes its own file only
        second.delete()
        assertEquals("the first take", first.readText())
        assertTrue(third.exists())
    }
}
