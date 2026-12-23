package se.gendut.klipp

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.SequenceFormat
import se.gendut.klipp.engine.PendingSequence
import se.gendut.klipp.engine.formatIsOpen

/** A project that begins with sound: its first video still decides the format. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SequenceFormatTest {
    private val made = SequenceFormat(1920, 1080, 25.0)

    @Test fun theFirstVideoDecidesWhileNothingIsSeen() {
        assertTrue(formatIsOpen(made, made.copy(), seen = false))
        assertFalse("a picture or a caption is there", formatIsOpen(made, made, seen = true))
        assertFalse("a sequence with a chosen format", formatIsOpen(null, made, seen = false))
    }

    @Test fun onceDecidedItStaysAndAnUndoOpensItAgain() {
        assertFalse(formatIsOpen(made, SequenceFormat(1080, 1920, 25.0), seen = false))
        assertFalse(formatIsOpen(made, SequenceFormat(1920, 1080, 50.0), seen = false))
        assertTrue(formatIsOpen(made, SequenceFormat(1920, 1080, 25.0), seen = false))
    }

    @Test fun provisionalSequencesKeepTheChosenRateAndMix() {
        val params = PendingSequence(44100, true, 24.0).params("a")
        assertEquals(24.0, params.getDouble("fps"), 0.0)
        assertEquals(44100, params.getInt("sampleRate"))
        assertEquals("Mono", params.getString("mix"))
        assertFalse(PendingSequence().params("a").has("fps"))
    }

    @Test fun itIsKeptWithTheProject() {
        val f = SequenceFormat(1920, 1080, 30000 / 1001.0)
        assertEquals(f, SequenceFormat.fromJson(JSONObject(f.toJson().toString())))
        assertNull(SequenceFormat.fromJson(null))
        assertNull(SequenceFormat.fromJson(JSONObject("{}")))
    }
}
